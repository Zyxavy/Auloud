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

"""Streaming CBR MP3 and Ogg Opus encode via ffmpeg subprocess + ffprobe check (SW7).

One chapter = ONE ffmpeg process reading raw PCM (mono 24 kHz int16) on
stdin and writing 64 kbps MP3 or 32 kbps Ogg Opus, exactly as the
bundle spec requires ("encode from one continuous buffer"). ffmpeg runs as
a subprocess only — never linked.

The build streams normalized PCM16 from a private spool. Reference callers
can also supply a float32 buffer. Both use the same encoder and probe.

Post-encode check: the audio duration (via the shared SW2 probe helper
:func:`bundle.validate.probe_audio_ffprobe` — reused by import, not
duplicated) must agree with the sample-count duration within 50 ms. On
mismatch a loud :class:`DurationMismatchError` names the chapter and both
durations; timings are NEVER silently adjusted (encoder delay/padding gets
investigated, and the MP3 Info/Xing header stays — stripping it would break
gapless/seek metadata).

No network access.
"""

from __future__ import annotations

import shutil
import subprocess
import threading
from collections.abc import Iterable
from pathlib import Path

import numpy as np

from audio.assemble import AssembledChapter, ms_for_samples
from audio.stream import CHUNK_SAMPLES, StreamChapter
from bundle.validate import AudioProbeError, ProbeFn, probe_audio_ffprobe
from proc import no_window_kwargs
from tts.base import SAMPLE_RATE

#: MP3 encoder codec (spec: CBR via libmp3lame).
AUDIO_CODEC = "libmp3lame"
#: MP3 bitrate (spec: 64 kbps CBR).
BITRATE_KBPS = 64
OPUS_CODEC = "libopus"
OPUS_KBPS = 32
OPUS_FRAME_MS = 20
AUDIO_SUFFIX = {"mp3": ".mp3", "opus": ".ogg"}
#: Post-encode tolerance (spec section 6 rule 4; mirrors the validator).
DURATION_TOLERANCE_MS = 50
FFMPEG_HELP = (
    "Install ffmpeg (provides both ffmpeg and ffprobe), then re-run: winget install ffmpeg"
)


class EncodeError(Exception):
    """ffmpeg is missing, the encode failed, or the MP3 cannot be probed."""


class DurationMismatchError(EncodeError):
    """MP3 duration disagrees with the sample-count duration (> 50 ms)."""


def _ffmpeg_path() -> str:
    ffmpeg = shutil.which("ffmpeg")
    if ffmpeg is None:
        raise EncodeError(f"ffmpeg not found on PATH ({FFMPEG_HELP})")
    return ffmpeg


def _float_to_int16_bytes(chunk: np.ndarray) -> bytes:
    """Clip ``[-1, 1]`` float32 to int16 little-endian bytes (deterministic)."""
    clipped = np.clip(chunk, -1.0, 1.0) * 32767.0
    return clipped.astype(np.int16).tobytes()


def encode_chapter_pcm(
    pcm: np.ndarray,
    out_path: Path | str,
    *,
    expected_duration_ms: int,
    sample_rate: int = SAMPLE_RATE,
    chapter_label: str = "chapter",
    probe_fn: ProbeFn = probe_audio_ffprobe,
) -> int:
    """Stream ``pcm`` into ONE ffmpeg process and check playable duration.

    :param pcm: mono float32 audio at ``sample_rate`` (the exact
        :class:`AssembledChapter` buffer — timings come from this same
        data, never from re-measuring the MP3).
    :param out_path: destination .mp3 or .ogg (32 kbps Opus).
    :param expected_duration_ms: sample-count duration
        (``AssembledChapter.duration_ms``).
    :param chapter_label: name used in error messages (e.g. ``ch001``).
    :returns: the probed duration in ms (within 50 ms of
        ``expected_duration_ms``).
    :raises EncodeError: ffmpeg missing/failed or audio could not be probed.
    :raises DurationMismatchError: durations disagree — investigate
        encoder delay/padding; timings are left untouched.
    """
    if int(sample_rate) != SAMPLE_RATE:
        raise EncodeError(f"{chapter_label}: sample_rate must be {SAMPLE_RATE}, got {sample_rate}.")
    if expected_duration_ms <= 0:
        raise EncodeError(
            f"{chapter_label}: expected_duration_ms must be positive, got {expected_duration_ms}."
        )
    audio = np.asarray(pcm, dtype=np.float32).ravel()
    if audio.size == 0:
        raise EncodeError(f"{chapter_label}: nothing to encode (empty buffer).")
    if not np.all(np.isfinite(audio)):
        raise EncodeError(f"{chapter_label}: buffer is not finite (NaN or inf).")

    chunks = (
        _float_to_int16_bytes(audio[start : start + CHUNK_SAMPLES])
        for start in range(0, audio.size, CHUNK_SAMPLES)
    )
    return _encode_chunks(chunks, out_path, expected_duration_ms, chapter_label, probe_fn)


def _encode_chunks(
    chunks: Iterable[bytes],
    out_path: Path | str,
    expected_duration_ms: int,
    chapter_label: str,
    probe_fn: ProbeFn,
) -> int:
    ffmpeg = _ffmpeg_path()
    out = Path(out_path)
    out.parent.mkdir(parents=True, exist_ok=True)
    opus = out.suffix == AUDIO_SUFFIX["opus"]
    options = (
        [
            "-c:a",
            OPUS_CODEC,
            "-ac",
            "1",
            "-b:a",
            f"{OPUS_KBPS}k",
            "-vbr",
            "off",
            "-frame_duration",
            str(OPUS_FRAME_MS),
        ]
        if opus
        else ["-codec:a", AUDIO_CODEC, "-b:a", f"{BITRATE_KBPS}k"]
    )
    cmd = [
        ffmpeg,
        "-v",
        "error",
        "-y",
        "-f",
        "s16le",
        "-ac",
        "1",
        "-ar",
        str(SAMPLE_RATE),
        "-i",
        "pipe:0",
        *options,
        str(out),
    ]
    try:
        proc = subprocess.Popen(
            cmd,
            stdin=subprocess.PIPE,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            **no_window_kwargs(),  # console exes must not flash (per-spawn flag)
        )
    except OSError as exc:
        raise EncodeError(f"{chapter_label}: could not start ffmpeg: {exc}") from exc
    assert proc.stdin is not None
    assert proc.stderr is not None

    # Drain stderr on a separate thread while this thread streams PCM to
    # stdin: this avoids the Windows pipe deadlock where ffmpeg blocks on a
    # full stderr buffer while we block on a full stdin buffer.
    stderr_chunks: list[bytes] = []

    def _drain() -> None:
        try:
            while True:
                data = proc.stderr.read(4096)
                if not data:
                    break
                stderr_chunks.append(data)
        except Exception:
            pass

    drain_thread = threading.Thread(target=_drain, daemon=True)
    drain_thread.start()

    write_exc: list[BaseException] = []
    try:
        for chunk in chunks:
            proc.stdin.write(chunk)
        proc.stdin.close()
    except Exception as exc:  # noqa: BLE001 - recorded for caller
        write_exc.append(exc)
        try:
            proc.stdin.close()
        except Exception:
            pass

    drain_thread.join(timeout=300)
    try:
        proc.wait(timeout=300)
    except Exception as exc:
        proc.kill()
        raise EncodeError(f"{chapter_label}: ffmpeg encode failed: {exc}") from exc

    stderr = b"".join(stderr_chunks)
    if write_exc:
        exc = write_exc[0]
        if not isinstance(exc, BrokenPipeError):
            raise exc
        detail = stderr.decode("utf-8", "replace").strip().splitlines()
        raise EncodeError(
            f"{chapter_label}: ffmpeg stdin broke "
            f"(exit {proc.returncode}): {detail[0] if detail else 'unknown error'}"
        ) from exc
    if proc.returncode != 0:
        detail = stderr.decode("utf-8", "replace").strip().splitlines()
        raise EncodeError(
            f"{chapter_label}: ffmpeg failed "
            f"(exit {proc.returncode}): {detail[0] if detail else 'unknown error'}"
        )

    try:
        probe = probe_fn(out)
    except (AudioProbeError, OSError) as exc:
        raise EncodeError(f"{chapter_label}: {exc}") from exc
    label = "Opus" if opus else "MP3"
    if probe.duration_ms is None:
        raise EncodeError(f"{chapter_label}: could not determine {label} duration.")
    if not probe.cbr_frames:
        raise EncodeError(f"{chapter_label}: {label} has broken constant-bitrate frames.")
    drift = abs(probe.duration_ms - int(expected_duration_ms))
    if drift > DURATION_TOLERANCE_MS:
        raise DurationMismatchError(
            f"{chapter_label}: {label} duration {probe.duration_ms} ms differs from "
            f"sample-count duration {expected_duration_ms} ms by {drift} ms "
            f"(tolerance {DURATION_TOLERANCE_MS} ms) — encoder delay/padding "
            "suspected; investigate, do not adjust timings."
        )
    return probe.duration_ms


def _drain_and_raise(proc: subprocess.Popen[bytes], chapter_label: str, exc: Exception) -> None:
    """ffmpeg died mid-stream: collect stderr and raise a loud error."""
    try:
        _, stderr = proc.communicate(timeout=30)
    except Exception:
        stderr = b""
    detail = stderr.decode("utf-8", "replace").strip().splitlines()
    raise EncodeError(
        f"{chapter_label}: ffmpeg stdin broke "
        f"(exit {proc.returncode}): {detail[0] if detail else 'unknown error'}"
    ) from exc


def encode_assembled_chapter(
    assembled: AssembledChapter | StreamChapter,
    out_path: Path | str,
    *,
    chapter_label: str = "chapter",
    probe_fn: ProbeFn = probe_audio_ffprobe,
) -> int:
    """Encode an :class:`AssembledChapter` buffer; check its own duration.

    Thin wrapper so SW9 cannot pass a mismatched duration: the expected
    duration always comes from ``assembled.duration_ms`` (which itself came
    from ``ms_for_samples(sample_count)``).
    """
    expected = ms_for_samples(assembled.sample_count, assembled.sample_rate)
    if expected != assembled.duration_ms:
        raise EncodeError(
            f"{chapter_label}: assembled duration {assembled.duration_ms} ms "
            f"does not match its sample count ({expected} ms); refusing to encode."
        )
    if isinstance(assembled, StreamChapter):
        return _encode_chunks(
            assembled.pcm16_chunks(), out_path, assembled.duration_ms, chapter_label, probe_fn
        )
    return encode_chapter_pcm(
        assembled.pcm,
        out_path,
        expected_duration_ms=assembled.duration_ms,
        sample_rate=assembled.sample_rate,
        chapter_label=chapter_label,
        probe_fn=probe_fn,
    )
