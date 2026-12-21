# Auloud Scribe: turns ebooks into multi-voice audiobooks (PC tool).
# Copyright (C) 2026 Zyxavy
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU Affero General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
# GNU Affero General Public License for more details.
#
# You should have received a copy of the GNU Affero General Public License
# along with this program.  If not, see <https://www.gnu.org/licenses/>.

"""Sentence-audio cache keyed by the full synth hash (SW6).

The default stores loose PCM24 files as described below. Opting into
SCRIBE_CACHE_FORMAT=sqlite16 stores new entries as PCM16 FLAC in a
per-book SQLite database and still reads existing loose files.

Key = sha256(text, voice, speed, pitch, engine version); one FLAC file
per key under the cache dir (``<key>.flac``). A hit returns the stored
audio without touching the engine, so cast edits re-render only changed
lines and crashed builds resume.

Crash safety: writes go to a temp file in the same directory and are
atomically renamed into place, so a kill mid-write (SW9 kills builds on
purpose) can only ever leave a hidden ``.<key>.tmp-<pid>-<tid>.flac``
behind — never a truncated ``<key>.flac``. And a hit that fails to decode (torn
file from an older version, foreign bytes, 0-byte file) is deleted and
treated as a miss: re-synthesized, never returned partial.

Determinism contract: what resume requires is that every HIT decodes
identically — the same ``<key>.flac`` bytes give the same samples on
every read, so resumed builds produce identical bundles. The stored
format is FLAC with an explicit ``PCM_24`` subtype (libsndfile's default
is 16-bit, which would quantize harder); 24-bit keeps the cached audio
within ~1e-6 of the engine's float32 output. Float bit-exactness between
the pre-write array and the decoded hit is NOT promised and NOT needed.

Notes:

- ``pitch`` is key-only in v1 (Slice 4 applies it with ``pyrubberband``);
  changing it still invalidates, which is exactly what a later pitch-aware
  build needs.
- ``soundfile`` (BSD-3) needs system libsndfile; the bundled wheels ship
  it (verified libsndfile 1.2.2 on Windows), so no separate install step.
  If ``import soundfile`` ever fails, install the wheel's requirements and
  re-run ``scribe doctor``.
"""

from __future__ import annotations

import hashlib
import io
import logging
import math
import os
import re
import sqlite3
import threading
import time
import unicodedata
from collections.abc import Callable
from contextlib import AbstractContextManager, nullcontext
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from range_trace import span
from tts import packed_cache
from tts.base import TTSEngine, resample_mono

logger = logging.getLogger(__name__)

#: Sentences longer than this fall back to comma/semicolon splitting.
#: Why this value: ordinary prose sentences are ~100-300 characters, so
#: 1000 chars (≈150-200 words, ≈1 min of audio) only ever catches run-on
#: outliers; it keeps a single cache entry small and avoids one gigantic
#: phonemize/ONNX call, while Kokoro's own 510-phoneme window still
#: handles anything shorter internally. Documented, not tuned.
MAX_SYNTH_CHARS = 1000


# Characters that Kokoro cannot phonemize (emoji, zero-width marks, control
# chars) are stripped before synthesis so a single un-speakable glyph
# cannot abort a whole chapter. Both the cache key and the engine see the
# cleaned text, so Python and Rust stay in sync.
def sanitize_tts_text(text: str) -> str:
    out = []
    for ch in text:
        if ch in ("\u200b", "\u200c", "\u200d", "\ufeff", "\u2060"):
            continue
        cat = unicodedata.category(ch)
        # Drop control/format (C*) and "other symbols" (So) such as emoji.
        if cat.startswith("C") or cat == "So":
            continue
        out.append(ch)
    # Keep whitespace otherwise untouched so speakable text and cache keys
    # stay stable for ordinary sentences; only drop the bad glyphs.
    return "".join(out)


_SPLIT_RE = re.compile(r"(?<=[,;])")


def cache_key(text: str, voice: str, speed: float, pitch: float, engine_version: str) -> str:
    """Full-hash key over every input that can change the audio."""
    text = sanitize_tts_text(text)
    canonical = "|".join([text, voice, repr(float(speed)), repr(float(pitch)), engine_version])
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def cache_path(cache_dir: Path | str, key: str) -> Path:
    """File holding one cached sentence (compressed FLAC, lossless)."""
    return Path(cache_dir) / f"{key}.flac"


@dataclass
class CacheStats:
    """Hit/miss counters for one render run (MV7 build totals).

    Passed to :func:`get_or_synth` via ``stats``; a hit is a cache file
    that decoded, a miss is everything else that synthesized (including a
    present-but-undecodable file, which is deleted and re-rendered).
    Empty sentences return silence without touching the engine or the
    cache and count as neither. Callers sum per-chapter instances for
    the run totals ``build`` prints (``X cached, Y rendered``).
    """

    hits: int = 0
    misses: int = 0


def split_long_sentence(text: str) -> list[str]:
    """Split an over-long sentence on commas/semicolons (fallback).

    Delimiters stay attached to the preceding clause; parts are stripped
    and empties dropped. If there is no comma/semicolon to split on, the
    text is returned whole — the engine's own phoneme chunker then owns
    the length problem rather than this layer inventing word splits.
    """
    parts = [p.strip() for p in _SPLIT_RE.split(text)]
    parts = [p for p in parts if p]
    if len(parts) <= 1:
        return [text]
    return parts


def speech_parts(text: str) -> list[str]:
    text = sanitize_tts_text(text)
    if not text.strip():
        return []
    return split_long_sentence(text) if len(text) > MAX_SYNTH_CHARS else [text]


def packed_enabled() -> bool:
    return os.environ.get("SCRIBE_CACHE_FORMAT") == "sqlite16"


def cached_audio(cache_dir: Path | str, key: str, sample_rate: int) -> bool:
    if packed_enabled():
        audio = _read_cached(cache_path(cache_dir, key), sample_rate)
        return audio is not None and audio.size > 0
    try:
        return _read_flac(cache_path(cache_dir, key), sample_rate).size > 0
    except (OSError, RuntimeError, ValueError):
        return False


_MISS_LOCKS = [threading.Lock() for _ in range(256)]


def _open_entry(path: Path) -> bytes:
    """Read one cache entry's bytes.

    Opened in Python so a Windows sharing violation (a rename in flight) raises
    OSError here, where it is transient, rather than inside the decoder.
    """
    with open(path, "rb") as handle:
        return handle.read()


def _decode_flac(data: bytes, sample_rate: int) -> np.ndarray:
    """Decode FLAC bytes to mono float32 at ``sample_rate``; raises on bad data."""
    import soundfile as sf

    decoded, file_rate = sf.read(io.BytesIO(data), dtype="float32", always_2d=False)
    mono = np.asarray(decoded, dtype=np.float32)
    if mono.ndim > 1:
        mono = mono.mean(axis=1).astype(np.float32)
    mono = mono.ravel().astype(np.float32, copy=False)
    if int(file_rate) != int(sample_rate):
        mono = resample_mono(mono, int(file_rate), int(sample_rate))
    return mono


def _read_flac(path: Path, sample_rate: int) -> np.ndarray:
    return _decode_flac(_open_entry(path), sample_rate)


#: Serializes the rename of a finished cache entry into place. Chapter worker
#: threads (RT2) can reach the same key at once and on Windows two renames of
#: one target fail. Decoding and encoding run outside it, so warm reads stay
#: parallel; a reader holding an entry open can still make the rename fail,
#: which _replace_entry retries.
_IO_LOCK = threading.Lock()

#: Retry schedule for a read or rename that Windows refuses while another
#: thread holds the entry open.
_RETRY_DELAY_S = 0.05
_REPLACE_ATTEMPTS = 3


def _unlink_quietly(path: Path) -> None:
    """Delete a bad entry; a concurrent reader may hold it open (Windows)."""
    try:
        path.unlink(missing_ok=True)
    except OSError:
        pass


def _read_cached(path: Path, sample_rate: int) -> np.ndarray | None:
    """Decode a cache entry, or ``None`` when it is not a usable hit.

    Decoding runs outside ``_IO_LOCK`` so warm resumes read in parallel. An
    OSError while opening the entry is transient (Windows refuses the open
    during a rename): it is retried once and never deletes the entry. A
    present-but-undecodable file (torn write, foreign bytes, 0-byte) is
    deleted and reported as a miss, never returned.
    """
    if packed_enabled():
        try:
            data = packed_cache.read(path.parent, path.stem)
            if data:
                audio = _decode_flac(data, sample_rate)
                if audio.size:
                    return audio
        except (sqlite3.Error, OSError, RuntimeError, ValueError, TypeError) as exc:
            # A subsequent frame replaces a damaged blob. Leave a damaged
            # database in place since other workers may still have it open.
            logger.warning("Cannot read packed speech %s: %s", path.stem, exc)
    if not path.is_file():
        return None
    for attempt in range(2):
        try:
            data = _open_entry(path)
        except OSError:
            if attempt == 0:
                time.sleep(_RETRY_DELAY_S)
            continue
        try:
            return _decode_flac(data, sample_rate)
        except Exception:
            # Broad catch is deliberate — any decode failure means "not a
            # valid hit" (soundfile raises LibsndfileError, a RuntimeError).
            _unlink_quietly(path)
            return None
    return None


def _store_cached(path: Path, audio: np.ndarray, sample_rate: int) -> None:
    """Store one cache entry (encoded outside the lock, renamed under it)."""
    if packed_enabled():
        _store_batch([(path, audio)], sample_rate)
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    _write_flac_atomic(path, audio, sample_rate)


def _store_batch(entries: list[tuple[Path, np.ndarray]], sample_rate: int) -> None:
    """Publish one book's synthesis frame, retaining loose storage as fallback."""
    if not entries:
        return
    cache_dir = entries[0][0].parent
    if any(path.parent != cache_dir for path, _ in entries):
        raise ValueError("A synthesis frame must belong to one book")
    cache_dir.mkdir(parents=True, exist_ok=True)
    if packed_enabled():
        import soundfile as sf

        blobs = []
        for path, audio in entries:
            buffer = io.BytesIO()
            sf.write(buffer, audio, sample_rate, format="FLAC", subtype="PCM_16")
            blobs.append((path.stem, buffer.getvalue()))
        try:
            packed_cache.store(cache_dir, blobs)
            return
        except sqlite3.Error as exc:
            logger.warning("Cannot pack speech, storing loose files: %s", exc)
    for path, audio in entries:
        _write_flac_atomic(path, audio, sample_rate)


def _replace_entry(tmp: Path, path: Path) -> bool:
    """Rename ``tmp`` over ``path``; False when the entry stays locked.

    Each attempt takes ``_IO_LOCK`` on its own, so the backoff sleep runs
    unlocked. An entry that is still locked after every attempt is not cached;
    the caller still returns the audio it synthesized.
    """
    for attempt in range(1, _REPLACE_ATTEMPTS + 1):
        try:
            with _IO_LOCK:
                os.replace(tmp, path)
            return True
        except PermissionError as exc:
            if attempt == _REPLACE_ATTEMPTS:
                logger.warning(
                    "cache entry %s not stored: still locked after %d tries (%s)",
                    path.name,
                    attempt,
                    exc,
                )
                return False
        time.sleep(_RETRY_DELAY_S * attempt)
    return False


def _check_finite(name: str, value: float) -> None:
    """Reject NaN/inf at the cache boundary (they'd key but never synth)."""
    try:
        number = float(value)
    except (TypeError, ValueError) as exc:
        raise ValueError(f"{name} must be a number, got {value!r}.") from exc
    if not math.isfinite(number):
        raise ValueError(f"{name} must be finite, got {value!r}.")


def _write_flac_atomic(path: Path, audio: np.ndarray, sample_rate: int) -> None:
    """Write ``audio`` to ``path`` atomically (temp file + rename).

    ``os.replace`` within one directory is atomic, so readers only ever
    see the complete file or nothing. A failed encode removes the temp file
    and re-raises. A rename that stays locked drops the entry instead (it is
    simply not cached) and removes the temp file; the audio is never lost.

    The temp name carries the thread id as well as the pid so two stores can
    never share a temp path. Encoding and fsync run unlocked; only each rename
    attempt holds ``_IO_LOCK`` (see :func:`_replace_entry`).
    """
    import soundfile as sf

    tmp = path.with_name(f".{path.name}.tmp-{os.getpid()}-{threading.get_ident()}.flac")
    try:
        sf.write(str(tmp), audio, sample_rate, format="FLAC", subtype="PCM_24")
        with open(tmp, "r+b") as handle:
            handle.flush()
            os.fsync(handle.fileno())
        stored = _replace_entry(tmp, path)
    except BaseException:
        tmp.unlink(missing_ok=True)
        raise
    if not stored:
        _unlink_quietly(tmp)


def _untimed(_stage: str) -> AbstractContextManager[None]:
    """Default stage timer: records nothing."""
    return nullcontext()


def get_or_synth(
    engine: TTSEngine,
    text: str,
    voice: str,
    speed: float,
    pitch: float,
    cache_dir: Path | str,
    *,
    stats: CacheStats | None = None,
    pending: dict[Path, np.ndarray] | None = None,
    timer: Callable[[str], AbstractContextManager[object]] = _untimed,
) -> np.ndarray:
    """Return sentence audio, synthesizing only on cache miss.

    Empty/whitespace-only sentences return zero-length audio without
    touching the engine (or the cache, or ``stats``). Over-long sentences
    split via :func:`split_long_sentence` and each clause is cached
    individually, so a resumed build reuses the clauses it already
    rendered. Non-finite ``speed``/``pitch`` raise ``ValueError`` before any
    key is built. A present-but-undecodable file is deleted and treated as
    a miss, never returned.
    """
    parts = speech_parts(text)
    if not parts:
        return np.zeros(0, dtype=np.float32)
    _check_finite("speed", speed)
    _check_finite("pitch", pitch)
    if len(parts) > 1:
        chunks = [
            get_or_synth(
                engine,
                part,
                voice,
                speed,
                pitch,
                cache_dir,
                stats=stats,
                pending=pending,
                timer=timer,
            )
            for part in parts
        ]
        if any(chunk.size == 0 for chunk in chunks):
            return np.zeros(0, dtype=np.float32)
        return np.concatenate(chunks).astype(np.float32, copy=False)

    text = parts[0]
    key = cache_key(text, voice, speed, pitch, engine.engine_version)
    path = cache_path(cache_dir, key)
    with timer("cache_read"), span("cache_read"):
        cached = _read_cached(path, engine.sample_rate)
    if cached is not None and cached.size:
        if stats is not None:
            stats.hits += 1
        return cached

    with _MISS_LOCKS[int(key[:2], 16)]:
        cached = pending.get(path) if pending is not None else None
        if cached is None:
            cached = _read_cached(path, engine.sample_rate)
        if cached is not None and cached.size:
            if stats is not None:
                stats.hits += 1
            return cached
        try:
            with timer("synth_total"), span("synthesis"):
                synthesized = engine.synth(text, voice, speed)
            audio = np.asarray(synthesized, dtype=np.float32).ravel()
        except Exception as exc:  # noqa: BLE001 - kokoro raises on un-phonemizable text
            if "produced no phonemes" in str(exc) or "Nothing to synthesize" in str(exc):
                audio = np.zeros(0, dtype=np.float32)
            else:
                raise
        if not audio.size:
            return audio
        with timer("cache_write"), span("cache_write"):
            if pending is None:
                _store_cached(path, audio, engine.sample_rate)
            else:
                pending[path] = audio
        if stats is not None:
            stats.misses += 1
        return audio
