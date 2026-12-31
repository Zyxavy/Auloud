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

"""``scribe build`` pipeline (SW9, MV6 staleness): work folder -> chapters -> bundle.

Chapter by chapter: script sentences -> SW6 cache/engine
(:func:`tts.cache.get_or_synth`) -> SW7 assembly
(:func:`audio.stream.assemble_chapter`, timings come from that same
continuous buffer — never reimplemented here) -> SW7 encode
(:func:`audio.encode.encode_assembled_chapter`) -> SW8 writer
(:func:`bundle.writer.write_bundle`, which runs the SW2 validator gate).

Draft freshness (MV6, decision 1): :func:`ensure_script` runs ``draft``
first when the work folder lacks a fresh script. Fresh means
``script.json`` exists AND its ``source_sha256`` matches the source file's
current sha256 AND its ``attribution_rules_version`` matches
:data:`text.attribution.ATTRIBUTION_RULES_VERSION`; anything else
(missing file, unreadable JSON, shape error, sha mismatch, version
mismatch or missing version on legacy scripts) re-drafts. ``cast.yaml``
edits NEVER trigger a re-draft (editing cast needs only build).

Multi-voice rendering (MV7, decisions 4-5): every sentence resolves to
``(character, engine, voice, speed, gain)`` via :func:`resolve_sentence_voice`
(narration sentences take the narrator entry; dialogue sentences go
through :func:`text.cast.resolve_speaker` with their chapter/block/quote
key and text). The gender hint is re-derived at build with
:func:`text.speakers.gender_hint_for` from the raw speaker plus the
sentence text: it only steers the generic fallback, so the lightweight
hint is enough — threading the draft's full-context hint through
``script.json`` would reshape the work file and force every book to
re-draft for no audible difference, and running the spaCy tagger at build
would drag the model into packaging (the MV4 lesson). Accepted v1 risk:
build sees only the single sentence text while draft votes from paragraph
context (prev plus block plus next), so the two hints can disagree on
edge cases and pick different generics; the resolved voice still lands in
the fingerprint, so any flip re-renders that chapter. ``"unknown"`` and
any other raw surface resolve to a generic, never crash. Speed offsets
only, no pitch shifting (decision 4). Per-voice leveling happens in
:func:`audio.stream.assemble_chapter` (decision 5), never in the cache.

Resume: each private chapter pair lives under render/ for MP3 or
render-opus/ for Opus. A chapter is skipped when :func:`chapter_up_to_date`
finds valid audio plus matching timings already on disk: same sentence
``(sid, speaker, text, spans)`` sequence as the script
(see :func:`_sentence_key`), same chapter title
and block structure (break blocks carry pauses but no sentences), same
cast voices/speeds, pitch and engine version, and the same assembly
fingerprint (:func:`_assembly_fingerprint` — pause/loudness/encode
constant values read live from their modules plus manual
:data:`BUFFER_VERSION` for construction-code changes), plus audio whose
ffprobe duration agrees within 50 ms and whose frames are intact CBR. Skipped chapters are never
re-synthesized, re-assembled, or re-encoded — finished files are untouched,
and sentence-audio cache hits make even re-rendered chapters cheap.
The JSON commits the audio digest and any fallback silence. Resume retries
chapters with omissions, missing evidence or a different take on disk.

Strictness: ``--strict`` aborts the whole build on the first chapter error
(no bundle is written). Non-strict renders every remaining chapter, then
raises :class:`BuildError` listing all failed chapters (still no bundle:
the SW8 writer requires contiguous 1..N chapters, so a bundle with gaps
cannot be represented — the failure is recorded in ``scribe.log`` and in
the exception message instead).

Orphan cleanup: reruns never leave orphaned chapters.
:func:`remove_stale_chapter_files` deletes ``chNNN`` audio/text files whose
index exceeds the current chapter count, in both the render dir and the
output bundle dir (reusing one output dir for a shorter book is the usual
trigger; a per-book render dir can only go stale if extraction rules
change under the same source bytes). Render cleanup runs before the
render loop, so it holds on abort paths too; bundle cleanup runs after
the writer succeeds.

Identical-bundle definition: killing a build and rerunning it produces a
bundle that is byte-identical to an uninterrupted build EXCEPT
``manifest.json``'s ``created_at`` (UTC now, seconds precision — different
by design, see the SW8 writer docs). :func:`compare_bundles` implements
exactly this comparison and the kill-simulation test uses it.

Progress and totals: a ``rich`` progress bar with ETA tracks chapter
rendering (disable with ``show_progress=False``); every terminal run
appends to ``<work-dir>/<book-id>/scribe.log``, and
:func:`format_summary` renders the total-audio / wall-time / real-time
factor lines the CLI prints. Real kills (SIGKILL) write no log entry;
the ``fail_after`` test hook below raises cleanly *and* logs, so it is a
louder stand-in, not a silent one.

No network access; ffmpeg/ffprobe run as subprocesses only.
"""

from __future__ import annotations

import json
import os
import re
import sys
import threading
import time
from collections.abc import Callable, Collection, Iterator, Mapping, Sequence
from concurrent.futures import FIRST_COMPLETED, Future, ThreadPoolExecutor, wait
from contextlib import contextmanager
from dataclasses import dataclass, field, replace
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

import numpy as np

from audio import review
from audio.listening import Playback, playback_order
from audio.narration import Narration, PROFILES
from audio.speech_check import inspect_speech
from audio.stream import assemble_chapter
from audio.encode import encode_assembled_chapter
import audio.assemble as assemble_mod
import audio.encode as encode_mod
from bundle.models import Block, ChapterFile, Sentence, Voice
from bundle.validate import (
    AudioProbeError,
    ChapterProbe,
    DURATION_TOLERANCE_MS,
    ValidationResult,
    probe_audio_ffprobe,
    validate_sentence_timings,
)
from bundle.writer import VOICE_PITCH, write_bundle
from draft import (
    CAST_FILENAME,
    book_id_for_file,
    book_id_for_range,
    format_duration,
    format_range_compact,
    run_draft,
    sha256_of_file,
)
from draft_store import IndexedChapters, read_script
from range_trace import event, span
from text.cast import (
    NARRATOR,
    NARRATOR_ENGINE,
    ResolvedVoice,
    _entry_engine,
    cast_engines,
    read_cast,
    validate_cast,
)
from text.dialogue_cast import resolve_dialogue_voice
from tts.base import TTSEngine
from tts.cache import CacheStats, cache_key, cached_audio, get_or_synth, speech_parts
from tts.cache_management import enforce_budget

#: Work-folder layout under ``<work_root>/<book-id>/``.
CACHE_DIRNAME = "cache"
RENDER_DIRNAME = "render"
LOG_FILENAME = "scribe.log"

#: Extra top-level key in render text JSON holding the render fingerprint
#: (per-chapter: title, block structure, cast voices/speeds, pitch,
#: engine version, assembly version). Never reaches the bundle:
#: render JSON is re-parsed with :meth:`ChapterFile.from_dict` (which
#: ignores unknown keys) and the bundle is written from those objects.
RENDER_FINGERPRINT_KEY = "render"

#: ``chNNN`` file stems, with numeric index (any width, e.g. ch001/ch1000).
_CHAPTER_STEM_RE = re.compile(r"^ch(\d+)$")

#: Manual version for chapter-buffer/timing construction baked into the
#: render fingerprint. Bump this integer ONLY when you change how the PCM
#: buffer or sentence timings are built in a way no fingerprinted constant
#: captures — e.g. the concatenation/silence-skipping order in
#: ``audio.stream.assemble_chapter``, the timing math
#: (``ms_for_samples``/``samples_for_ms`` usage), the loudness-gain
#: application order in ``run_build``, or ``_with_timings`` here.
#: Do NOT bump for pause lengths, loudness target, or encode settings
#: (those are fingerprinted automatically from their constants — see
#: :func:`_assembly_fingerprint`), nor for cast/engine/script edits (those
#: are separate fingerprint fields). A bump re-renders every chapter once.
#: Version 2: MV7 review fix carries ``kind``/``split_pair`` in the
#: fingerprint voices (see :func:`_fingerprint`), so pre-fix renders
#: (which ignored the tag link) invalidate exactly once.
BUFFER_VERSION = 2


def _render_dir(work_dir: Path, codec: str) -> Path:
    return work_dir / (RENDER_DIRNAME if codec == "mp3" else "render-opus")


def _assembly_fingerprint(codec: str = "mp3") -> dict[str, Any]:
    """Assembly fingerprint from the ACTUAL constant values (no hand bump).

    Reads pause lengths (``PAUSE_*_MS``), the loudness target
    (``PEAK_TARGET_DBFS``/``PEAK_TARGET``) via ``audio.assemble``, and the
    encode settings (``AUDIO_CODEC``/``BITRATE_KBPS``) via ``audio.encode``
    — imported live from those modules (never duplicated here), so any
    constant edit invalidates renders automatically. ``BUFFER_VERSION``
    covers only construction-code changes constants cannot capture.
    """
    return {
        "pauses_ms": {
            "sentence": assemble_mod.PAUSE_SENTENCE_MS,
            "para": assemble_mod.PAUSE_PARA_MS,
            "heading": assemble_mod.PAUSE_HEADING_MS,
            "break": assemble_mod.PAUSE_BREAK_MS,
            "tag": assemble_mod.PAUSE_TAG_MS,
        },
        "peak_target_dbfs": assemble_mod.PEAK_TARGET_DBFS,
        "peak_target": assemble_mod.PEAK_TARGET,
        "encode": (
            {"codec": encode_mod.AUDIO_CODEC, "bitrate_kbps": encode_mod.BITRATE_KBPS}
            if codec == "mp3"
            else {
                "codec": encode_mod.OPUS_CODEC,
                "bitrate_kbps": encode_mod.OPUS_KBPS,
                "frame_duration_ms": encode_mod.OPUS_FRAME_MS,
                "vbr": False,
            }
        ),
        "buffer": BUFFER_VERSION,
        "speech_check": 1,
    }


class BuildError(ValueError):
    """``scribe build`` cannot proceed or a chapter failed (see message)."""


class SpeechReviewRequired(BuildError):
    """The selected chapters are ready for review before publication."""

    def __init__(self, message, *, source_book_id, bundle_id, selected, pending):
        super().__init__(message)
        self.source_book_id = source_book_id
        self.bundle_id = bundle_id
        self.selected = selected
        self.pending = pending


class BuildStoppedError(BuildError):
    """Cooperative stop at a sentence boundary (pause/cancel, UI1).

    Subclasses :class:`BuildError` so existing ``except BuildError`` paths
    stay intact; callers needing the distinction catch this first. The
    partial chapter's render files are removed before raising, so resume
    re-renders it fully (atomicity) while sentence-cache hits keep the
    resume cheap (only uncached sentences re-synthesize, the MV7 path).
    """


class _IndexedChapterFiles(Sequence[ChapterFile]):
    def __init__(self, rows: IndexedChapters):
        self.rows = rows

    def __len__(self) -> int:
        return len(self.rows)

    def __getitem__(self, index):
        if isinstance(index, slice):
            return [self[i] for i in range(*index.indices(len(self)))]
        return ChapterFile.from_dict(self.rows[index])


def script_chapters(rows: Sequence[dict]) -> Sequence[ChapterFile]:
    """Keep indexed drafts seekable and validate legacy drafts as before."""
    if isinstance(rows, IndexedChapters):
        return _IndexedChapterFiles(rows)
    return [ChapterFile.from_dict(row) for row in rows]


@dataclass
class ScriptInfo:
    """Outcome of :func:`ensure_script` (fresh script or a just-run draft)."""

    chapters: Sequence[ChapterFile] = field(default_factory=list)
    work_dir: Path = Path(".")
    book_id: str = ""
    sha256: str = ""
    title: str = ""
    redrafted: bool = False

    def selected(self, numbers: list[int]) -> Iterator[ChapterFile]:
        """Resolve source numbers in playback order without fetching other chapter bodies."""
        if isinstance(self.chapters, _IndexedChapterFiles):
            positions = {n: i for i, n in enumerate(self.chapters.rows.numbers)}
        else:
            positions = {c.chapter: i for i, c in enumerate(self.chapters)}
        for number in numbers:
            yield self.chapters[positions[number]]


@dataclass
class BuildResult:
    """Outcome of :func:`run_build` (the bundle passed the writer's gate)."""

    book_id: str
    title: str
    work_dir: Path
    bundle_dir: Path
    log_path: Path
    chapters_total: int
    rendered: int
    skipped: int
    failed: list[int] = field(default_factory=list)
    omitted_sentences: dict[int, list[int]] = field(default_factory=dict)
    total_sentences: int = 0
    total_audio_ms: int = 0
    wall_seconds: float = 0.0
    rtf: float = 0.0
    strict: bool = False
    cache_hits: int = 0
    cache_misses: int = 0
    # UI1 range fields (full builds: selected == all source chapters).
    source_chapters_total: int = 0
    selected_chapters: list[int] = field(default_factory=list)
    page_resolution: str = ""
    is_range: bool = False


@dataclass
class ChapterOutcome:
    """One chapter's render result (the unit of work for the worker pool).

    :func:`_run_build_locked` builds these one per chapter and folds them
    into run state in completion order, so the fold logic is identical
    whether one chapter renders at a time or several do (RT2). Nothing but
    the returned outcome is shared between a chapter render and the run.
    """

    index: int
    title: str
    hit: bool = False  # up-to-date chapter: nothing rendered
    timed: ChapterFile | None = None
    plan: dict[int, ResolvedVoice] | None = None
    audio_path: Path | None = None
    audio_ms: int = 0
    stats: CacheStats | None = None
    sentences: int = 0
    omitted_sids: list[int] = field(default_factory=list)
    wall_s: float = 0.0
    error: str | None = None  # chapter-level failure reason (non-strict)
    encode_future: Future[None] | None = None


@dataclass
class PlanResult:
    """Outcome of :func:`plan_build` (dry run, no audio rendered).

    ``cached_sentences`` counts sentences in up-to-date chapters (skip);
    ``to_render_sentences`` counts sentences in chapters needing render.
    ``estimated_seconds`` uses recent RTF from ``build_stats.json`` (last
    20 chapter timings in the work dir); ``None`` when no history exists.
    """

    book_id: str
    title: str
    work_dir: Path
    source_chapters_total: int = 0
    selected_chapters: list[int] = field(default_factory=list)
    cached_chapters: int = 0
    to_render_chapters: int = 0
    cached_sentences: int = 0
    to_render_sentences: int = 0
    total_audio_ms_cached: int = 0
    estimated_seconds: float | None = None
    rtf_used: float | None = None
    page_resolution: str = ""
    is_range: bool = False


def create_engine(models_dir: Path | str = Path("models"), *, device: str = "auto") -> TTSEngine:
    """Build the Slice 2 TTS engine (Kokoro, D-023) from ``models_dir``.

    :param device: UI1 ``--device`` (``auto``/``cpu``/``cuda``; default
        ``auto`` = CUDA provider only when ``onnxruntime`` reports it,
        else CPU). ``cpu`` forces CPU (the old path, byte-identical);
        ``cuda`` forces CUDA or fails cleanly. No packaging change.
    :raises BuildError: runtime/models missing or unreadable (clean message,
        no traceback from deep inside the engine stack).
    :raises BuildError: bad ``device`` or unavailable CUDA (``device:
        bad-device`` / ``device: cuda-unavailable`` rule names).
    """
    from tts.kokoro import resolve_model_paths

    normalized = str(device or "auto").strip().lower()
    if normalized not in ("auto", "cpu", "cuda"):
        raise BuildError(f"device: bad-device: {device!r} must be one of ['auto', 'cpu', 'cuda']")
    if normalized in ("auto", "cpu"):
        # CPU path stays exactly the old constructor when CUDA is absent
        # (byte-identical behavior for the common case). ``auto`` with a
        # CUDA-capable onnxruntime goes through the device module.
        if normalized == "cpu":
            try:
                from tts.kokoro import KokoroEngine

                model_path, voices_path = resolve_model_paths(models_dir)
                return KokoroEngine(model_path, voices_path)
            except (ImportError, FileNotFoundError, ValueError, OSError) as exc:
                raise BuildError(f"cannot init TTS engine: {exc}") from exc
    from tts.inference import create_engine_with_device

    try:
        return create_engine_with_device(models_dir, device=normalized)
    except (ImportError, FileNotFoundError, ValueError, OSError) as exc:
        raise BuildError(f"cannot init TTS engine: {exc}") from exc


def _read_json(path: Path) -> Any:
    """Parse ``path`` as UTF-8 JSON (any decode/shape error propagates)."""
    return json.loads(path.read_text(encoding="utf-8"))


#: Recent-RTF window for ``plan_build`` estimates (last N chapter timings).
PLAN_RTF_WINDOW = 20
#: Persisted chapter timings for RTF estimates (next to the work dir).
BUILD_STATS_FILENAME = "build_stats.json"


def _chapter_page_ranges(chapters: Sequence[ChapterFile]) -> dict[int, tuple[int, int]]:
    """``{source_chapter: (min_page, max_page)}`` from sentence provenance.

    Chapters with no paged sentences are absent (EPUB books resolve no
    pages; ``--pages`` on them is a clean error naming the rule).
    """
    if isinstance(chapters, _IndexedChapterFiles):
        return chapters.rows.page_ranges
    ranges: dict[int, tuple[int, int]] = {}
    for chapter in chapters:
        pages = [
            s.page
            for s in chapter.sentences_in_order()
            if isinstance(s.page, int) and not isinstance(s.page, bool)
        ]
        if pages:
            ranges[chapter.chapter] = (min(pages), max(pages))
    return ranges


def _resolve_selection(
    chapters: Sequence[ChapterFile],
    *,
    chapters_spec: str | None,
    pages_spec: str | None,
) -> tuple[list[int], str]:
    """Source chapter numbers to render plus a human resolution string.

    ``draft`` ALWAYS processes the whole book; this only selects what
    ``build`` renders. ``--chapters`` parses directly; ``--pages`` resolves
    via sentence ``page`` provenance to covering chapters (whole chapters
    render). Both together raise :class:`BuildError` naming
    ``chapters-pages-exclusive``. Empty resolution (pages with no paged
    chapters, e.g. EPUB) raises naming ``pages-need-pdf``.
    """
    from selection import chapters_for_pages, parse_range_spec

    total = len(chapters)
    if chapters_spec and pages_spec:
        raise BuildError(
            "build: chapters-pages-exclusive: --chapters and --pages "
            "cannot be used together (pick one range form)"
        )
    if pages_spec:
        ranges = _chapter_page_ranges(chapters)
        if not ranges:
            raise BuildError(
                "build: pages-need-pdf: --pages needs PDF page provenance "
                "(this book has no sentence pages; EPUB books use --chapters)"
            )
        max_page = max(last for _, last in ranges.values())
        wanted_pages = parse_range_spec(pages_spec, total=max_page, kind="pages")
        covering = chapters_for_pages(ranges, wanted_pages)
        if not covering:
            raise BuildError(
                f"build: pages-no-cover: pages {pages_spec!r} cover no chapters "
                f"(book pages 1..{max_page})"
            )
        compact_pages = pages_spec.strip()
        resolution = (
            f"pages {compact_pages} map to chapter(s) "
            f"{','.join(str(c) for c in covering)} "
            f"(whole covering chapters render)"
        )
        return covering, resolution
    if chapters_spec:
        selected = parse_range_spec(chapters_spec, total=total, kind="chapters")
        return selected, ""
    return list(range(1, total + 1)), ""


def _parse_forced_chapters(force_chapters: Any, total: int) -> set[int]:
    """Source chapters whose resume-cache read is bypassed (``--force-chapters``).

    Accepts the CLI's comma/range string (validated by
    :func:`selection.parse_range_spec`, so a bad range raises ``ValueError``
    with the ``chapters: bad-range: ...`` shape the CLI prints) or an
    iterable of chapter numbers. ``None``/empty = nothing forced.
    """
    if force_chapters is None:
        return set()
    if isinstance(force_chapters, str):
        if not force_chapters.strip():
            return set()
        from selection import parse_range_spec

        return set(parse_range_spec(force_chapters, total=total, kind="chapters"))
    try:
        return {int(x) for x in force_chapters}
    except (TypeError, ValueError):
        return set()


def _load_build_stats(work_dir: Path) -> list[dict[str, Any]]:
    """Recent chapter timings from ``build_stats.json`` (empty when absent)."""
    path = Path(work_dir) / BUILD_STATS_FILENAME
    if not path.is_file():
        return []
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return []
    if not isinstance(data, list):
        return []
    return [e for e in data if isinstance(e, dict)]


def _record_build_stats(work_dir: Path, entries: list[dict[str, Any]], *, keep: int = 100) -> None:
    """Append chapter timings to ``build_stats.json`` (best-effort, no raise).

    Choice documented for UI1: a small JSON next to the work dir (not cache
    metadata: cache files know hits but not wall time or audio length, and
    a sidecar stays readable for the UI preflight without scanning
    thousands of FLACs). Keeps the last ``keep`` entries.
    """
    if not entries:
        return
    path = Path(work_dir) / BUILD_STATS_FILENAME
    try:
        existing = _load_build_stats(path.parent)
        merged = (existing + entries)[-keep:]
        path.write_text(
            json.dumps(merged, sort_keys=True, indent=2) + "\n",
            encoding="utf-8",
            newline="\n",
        )
    except OSError:
        pass


def _recent_rtf(work_dir: Path, *, window: int = PLAN_RTF_WINDOW) -> float | None:
    """Mean machine RTF over the last ``window`` chapter timings, or ``None``.

    RT3: a chapter's ``wall_s`` is measured while up to ``workers - 1`` other
    chapters render alongside it, so the raw ratio is the *contended* rate.
    Scaling each entry by the workers of its own run recovers audio-seconds
    per wall-second; older files have no key and stay serial (1).
    """
    stats = _load_build_stats(work_dir)[-window:]
    ratios: list[float] = []
    for entry in stats:
        try:
            audio_ms = float(entry.get("audio_ms", 0))
            wall_s = float(entry.get("wall_s", 0))
            workers = float(entry.get("workers", 1) or 1)
        except (TypeError, ValueError):
            continue
        if audio_ms > 0 and wall_s > 0:
            ratios.append((audio_ms / 1000.0) / wall_s * workers)
    if not ratios:
        return None
    return sum(ratios) / len(ratios)


def ensure_script(source: Path | str, *, work_root: Path | str = Path(".scribe")) -> ScriptInfo:
    """Return a fresh script for ``source``, drafting first when stale.

    Fresh means ``<work_root>/<book-id>/script.json`` exists AND its
    ``source_sha256`` matches the source file's current sha256 AND its
    ``attribution_rules_version`` matches
    :data:`text.attribution.ATTRIBUTION_RULES_VERSION`. Anything else
    (missing file, bad JSON, shape error, sha mismatch, version mismatch
    or missing version — e.g. the source changed since the draft, or MV2-MV4
    logic changed) runs :func:`draft.run_draft` again. ``cast.yaml`` is
    never consulted here: editing it needs only build, never a re-draft.

    :raises BuildError: the source file is missing/unreadable.
    :raises DraftError: drafting a stale/missing script failed.
    """
    from text.attribution import ATTRIBUTION_RULES_VERSION

    src = Path(source)
    if not src.is_file():
        kind = "PDF" if src.suffix.lower() == ".pdf" else "EPUB"
        raise BuildError(f"{kind} not found: {src}")
    try:
        book_id, sha = book_id_for_file(src)
    except OSError as exc:
        raise BuildError(f"{src.name}: cannot read source file: {exc}") from exc

    work_dir = Path(work_root) / book_id
    try:
        data = read_script(work_dir)
        if (
            data.get("source_sha256") == sha
            and data.get("attribution_rules_version") == ATTRIBUTION_RULES_VERSION
        ):
            chapters = script_chapters(data["chapters"])
            if chapters:
                return ScriptInfo(
                    chapters=chapters,
                    work_dir=work_dir,
                    book_id=book_id,
                    sha256=sha,
                    title=str(data.get("title") or src.stem),
                )
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        pass  # Anything off about the old script -> re-draft below.

    result = run_draft(src, work_root=work_root)
    return ScriptInfo(
        chapters=list(result.chapters),
        work_dir=result.work_dir,
        book_id=result.book_id,
        sha256=result.sha256,
        title=result.title,
        redrafted=True,
    )


def _narrator_entry(cast_path: Path) -> tuple[str, float, str]:
    """``(voice, speed, engine)`` for the narrator entry of ``cast.yaml``."""
    if not cast_path.is_file():
        raise BuildError(f"cast file missing: {cast_path} (re-run `scribe draft`)")
    try:
        cast = read_cast(cast_path)
    except (OSError, ValueError) as exc:
        raise BuildError(f"{cast_path.name}: cannot read cast: {exc}") from exc
    entry = cast.get(NARRATOR)
    if not isinstance(entry, dict):
        raise BuildError(f"{cast_path.name}: no '{NARRATOR}' entry (needs engine, voice, speed)")
    voice = entry.get("voice")
    if not isinstance(voice, str) or not voice.strip():
        raise BuildError(f"{cast_path.name}: narrator entry needs a 'voice' id")
    try:
        speed = float(entry.get("speed", 1.0))
    except (TypeError, ValueError) as exc:
        raise BuildError(f"{cast_path.name}: narrator 'speed' is not a number") from exc
    return voice, speed, _entry_engine(entry)


def resolve_sentence_voice(
    cast: dict[str, Any],
    sentence: Sentence,
    *,
    chapter_index: int,
    narrator_voice: str,
    narrator_speed: float,
    narrator_engine: str = NARRATOR_ENGINE,
    emotion: str = "off",
) -> ResolvedVoice:
    """Resolve one script sentence to its synthesis settings and assembly gain.

    Narration (any ``kind`` other than ``dialogue``, which covers legacy
    pre-MV6 scripts whose sentences all default to narration) takes the
    narrator entry. Dialogue goes through :func:`text.cast.resolve_speaker`
    with the sentence's quote key (``(chapter, block, quote)`` when the
    script carries one, else the current chapter with no block/quote), its
    text (for text-match overrides), and a gender hint re-derived here
    with :func:`text.speakers.gender_hint_for` (see the module docstring
    for why the hint is not threaded through ``script.json``). Total, like
    resolution itself: ``"unknown"`` and any other surface fall through to
    a generic, never raise.

    ``emotion`` is the CLI mode (``off``/``speed``/``speed+gain``). The
    per-sentence tag is the draft-persisted ``sentence.emotion``; ``off``
    disables both speed and gain modulation.
    """
    if sentence.kind != "dialogue":
        return ResolvedVoice(
            character=NARRATOR,
            voice=narrator_voice,
            speed=narrator_speed,
            engine=narrator_engine,
        )
    mode = emotion.strip().lower()
    tag = (sentence.emotion or "") if mode != "off" else ""
    resolved = resolve_dialogue_voice(cast, sentence, chapter_index, emotion=tag)
    if mode != "speed+gain" and resolved.gain != 1.0:
        return replace(resolved, gain=1.0)
    return resolved


def resolve_chapter(
    cast: dict[str, Any],
    chapter: ChapterFile,
    *,
    narrator_voice: str,
    narrator_speed: float,
    narrator_engine: str = NARRATOR_ENGINE,
    emotion: str = "off",
) -> dict[int, ResolvedVoice]:
    """``sid -> ResolvedVoice`` for a chapter, in document order.

    The single source of truth for synthesis (which engine/voice/speed to
    render), assembly leveling (which voice group a sentence belongs to),
    and the render fingerprint (which sentences a cast edit affects), so
    the three can never disagree.
    """
    plan: dict[int, ResolvedVoice] = {}
    for sentence in chapter.sentences_in_order():
        plan[sentence.sid] = resolve_sentence_voice(
            cast,
            sentence,
            chapter_index=chapter.chapter,
            narrator_voice=narrator_voice,
            narrator_speed=narrator_speed,
            narrator_engine=narrator_engine,
            emotion=emotion,
        )
    return plan


@dataclass
class SpeechPlan:
    """Each missing cache key belongs to its first requesting source chapter."""

    cache_dir: Path
    owners: dict[str, int | None] = field(default_factory=dict)
    characters: int = 0
    narration: Narration = Narration()

    def requests(
        self,
        chapter: ChapterFile,
        voices: dict[int, ResolvedVoice],
        engines: Mapping[str, TTSEngine | None],
    ) -> tuple[list[dict[str, Any]], set[int]]:
        versions = {name: engine.engine_version for name, engine in engines.items() if engine}
        items = []
        waits_for = set()
        for sentence in chapter.sentences_in_order():
            voice = voices.get(sentence.sid)
            if voice is None:
                continue
            engine = engines.get(voice.engine)
            if engine is None:
                raise BuildError(f"Missing engine {voice.engine}")
            for part in speech_parts(self.narration.spoken(sentence.text)):
                key = cache_key(part, voice.voice, voice.speed, VOICE_PITCH, versions[voice.engine])
                if key not in self.owners:
                    if cached_audio(self.cache_dir, key, engine.sample_rate):
                        self.owners[key] = None
                    else:
                        self.owners[key] = chapter.chapter
                        self.characters += len(part.strip())
                        items.append(
                            dict(sid=len(items), text=part, voice=voice.voice, speed=voice.speed)
                        )
                owner = self.owners[key]
                if owner is not None:
                    waits_for.add(owner)
        return items, waits_for


def _resolve_engines(
    cast: dict[str, Any],
    primary: TTSEngine | None,
    extra: dict[str, TTSEngine] | None,
    models_dir: Path | str,
    device: str,
    *,
    strict: bool,
) -> dict[str, TTSEngine | None]:
    """Engine objects for every engine id the cast needs (SW2).

    Kokoro comes from the injected ``primary`` (tests) or
    :func:`create_engine` (same device/back-compat behavior as before);
    Piper from ``extra`` or a fresh :class:`tts.piper.PiperEngine` over
    ``models_dir``. Strict (real builds) raises :class:`BuildError` naming
    the missing piece; best-effort (preflight) records ``None`` so the
    caller degrades to estimates instead of failing.
    """
    needed = cast_engines(cast if isinstance(cast, dict) else {})
    engines: dict[str, TTSEngine | None] = {}
    extra = extra or {}
    if NARRATOR_ENGINE in needed:
        if primary is not None:
            engines[NARRATOR_ENGINE] = primary
        else:
            try:
                from tts.kokoro import DeferredKokoro

                def load_kokoro() -> TTSEngine:
                    return create_engine(models_dir, device=device)

                try:
                    engines[NARRATOR_ENGINE] = DeferredKokoro(models_dir, load_kokoro)
                except (FileNotFoundError, OSError, ValueError):
                    engines[NARRATOR_ENGINE] = load_kokoro()
            except BuildError:
                if strict:
                    raise
                engines[NARRATOR_ENGINE] = None
    for name in needed:
        if name == NARRATOR_ENGINE or name in engines:
            continue
        if name in extra:
            engines[name] = extra[name]
            continue
        if name == "piper":
            try:
                from tts.piper import PiperEngine

                engines[name] = PiperEngine(models_dir)
            except (ImportError, FileNotFoundError, OSError, ValueError) as exc:
                if strict:
                    raise BuildError(f"cannot init Piper engine: {exc}") from exc
                engines[name] = None
        elif strict:
            raise BuildError(f"cast needs unsupported engine {name!r}")
        else:
            engines[name] = None
    return engines


def _voice_lists(
    engines: dict[str, TTSEngine | None],
) -> tuple[Collection[str] | None, dict[str, Collection[str] | None]]:
    """``(kokoro_list, per_engine_map)`` for :func:`text.cast.validate_cast`."""
    kokoro = engines.get(NARRATOR_ENGINE)
    kokoro_list: Collection[str] | None = kokoro.voices if kokoro is not None else None
    per_engine = {
        name: (engine.voices if engine is not None else None) for name, engine in engines.items()
    }
    return kokoro_list, per_engine


def build_voices_map(
    cast: dict[str, Any],
    plans: list[dict[int, ResolvedVoice]],
    *,
    pitch: float = VOICE_PITCH,
) -> dict[str, Voice]:
    """Manifest ``voices`` from the RESOLVED cast (MV8).

    Keys are the resolved character keys (``narrator``, characters,
    collapsed ``default_female``/``default_male`` generics — never raw
    surfaces), one entry per character actually used across ``plans``
    (plus ``narrator`` always, so narration-only books keep the legacy
    single entry). ``(engine, voice, speed)`` come from the resolution
    itself (SW2: each entry carries its own cast engine), ``pitch`` is the
    writer constant. Narrator first, then sorted others, for deterministic
    manifests.
    """
    by_character: dict[str, ResolvedVoice] = {}
    for plan in plans:
        for resolved in plan.values():
            by_character.setdefault(resolved.character, resolved)
    if NARRATOR not in by_character:
        voice, speed, engine = narrator_entry_fallback(cast)
        by_character[NARRATOR] = ResolvedVoice(
            character=NARRATOR, voice=voice, speed=speed, engine=engine
        )
    ordered = [NARRATOR, *[k for k in sorted(by_character) if k != NARRATOR]]
    return {
        name: Voice(
            engine=by_character[name].engine,
            voice=by_character[name].voice,
            speed=by_character[name].speed,
            pitch=pitch,
        )
        for name in ordered
        if name in by_character
    }


def narrator_entry_fallback(cast: dict[str, Any]) -> tuple[str, float, str]:
    """Narrator settings for the voices map and read-only draft review."""
    from text.cast import NARRATOR_SPEED, NARRATOR_VOICE

    narrator = cast.get(NARRATOR) if isinstance(cast, dict) else None
    if not isinstance(narrator, dict):
        return NARRATOR_VOICE, NARRATOR_SPEED, NARRATOR_ENGINE
    voice = narrator.get("voice")
    speed = narrator.get("speed", NARRATOR_SPEED)
    try:
        speed_f = float(speed)
    except (TypeError, ValueError):
        speed_f = NARRATOR_SPEED
    return (
        voice if isinstance(voice, str) and voice.strip() else NARRATOR_VOICE,
        speed_f,
        _entry_engine(narrator),
    )


def remap_chapter_speakers(chapter: ChapterFile, plan: dict[int, ResolvedVoice]) -> ChapterFile:
    """Copy ``chapter`` with sentence ``speaker`` set to the resolved key.

    Timings, text, spans, page and draft fields ride along untouched; only
    ``speaker`` changes (raw surface -> resolved character key). Render
    artifacts keep the raw speakers (so :func:`chapter_up_to_date` still
    compares raw against raw); the bundle chapters are separate copies
    made from the timed chapters just before :func:`write_bundle`.
    EPUB-only in the D-039 triage sense: it carries ``page`` through when
    present but never validates it and drops ``ChapterFile.pages`` (EPUB
    has none; the writer recomputes authoritative marks from timings).
    PDF blocks-form chapters must use :func:`remap_pdf_chapter_speakers`.
    """
    blocks: list[Block] = []
    for block in chapter.blocks or []:
        sentences = [
            Sentence(
                sid=s.sid,
                speaker=plan[s.sid].character if s.sid in plan else s.speaker,
                start_ms=s.start_ms,
                end_ms=s.end_ms,
                text=s.text,
                spans=list(s.spans),
                kind=s.kind,
                confidence=s.confidence,
                quote=dict(s.quote) if s.quote is not None else None,
                split_pair=s.split_pair,
                page=s.page,
            )
            for s in block.sentences
        ]
        blocks.append(
            Block(
                id=block.id,
                type=block.type,
                level=block.level,
                text=block.text,
                sentences=sentences,
            )
        )
    return ChapterFile(
        spec_version=chapter.spec_version,
        chapter=chapter.chapter,
        title=chapter.title,
        duration_ms=chapter.duration_ms,
        blocks=blocks,
    )


def remap_pdf_chapter_speakers(chapter: ChapterFile, plan: dict[int, ResolvedVoice]) -> ChapterFile:
    """PDF-safe speaker remap: like :func:`remap_chapter_speakers` plus page rules.

    Block/sid addressing is identical (deterministic 1..N ids in both EPUB
    and PDF text path), so the sid-keyed ``plan`` lookup is shared logic.
    The exact difference (D-043): the EPUB function drops ``pages`` and
    never validates ``page`` (EPUB has neither); this variant requires
    every sentence to carry a 1-based ``page`` (else :class:`BuildError`,
    since the writer could not compute ``pages`` marks) and carries
    ``ChapterFile.pages`` through (the writer recomputes authoritative
    marks from final timings, so this is a placeholder, never trusted).
    Attribution/cast/multivoice resolution is otherwise unchanged.
    """
    for sentence in chapter.sentences_in_order():
        page = sentence.page
        if not isinstance(page, int) or isinstance(page, bool) or page < 1:
            raise BuildError(
                f"chapter {chapter.chapter}: sentence {sentence.sid} "
                f"missing 1-based page (got {page!r}): PDF remap needs provenance"
            )
    remapped = remap_chapter_speakers(chapter, plan)
    return ChapterFile(
        spec_version=remapped.spec_version,
        chapter=remapped.chapter,
        title=remapped.title,
        duration_ms=remapped.duration_ms,
        blocks=remapped.blocks,
        pages=list(chapter.pages) if chapter.pages is not None else None,
    )


def _fingerprint(
    cast: dict[str, Any],
    engines: Mapping[str, TTSEngine | None],
    chapter: ChapterFile,
    *,
    emotion: str = "off",
    narration: Narration = Narration(),
    codec: str = "mp3",
) -> dict[str, Any]:
    """Render fingerprint for one chapter: everything (besides sentence
    text) that can change its audio or its shipped JSON. The cast half is
    the per-sentence resolution (``[sid, character, engine, voice, speed,
    kind, split_pair, gain]`` in document order via :func:`resolve_chapter` plus
    the script ``kind``/``split_pair``), so a cast edit re-renders
    exactly the chapters holding affected sentences — and within them the
    sentence cache re-synthesizes only the changed lines. ``kind`` selects
    the narrator versus character voice and ``split_pair`` selects the
    short tag pause in assembly: carrying them here (rather than in
    :func:`_sentence_key`) is the cleaner seam because render JSON is
    written without draft fields, so a sentence-identity key could never
    see them on the stored side. SW2 adds the engine per row (an engine
    switch re-renders once) and versions every used engine (a runtime
    upgrade re-renders once). A chapter-title
    or block-structure edit (breaks carry pauses but no sentences)
    re-renders that chapter; any pause/loudness/encode constant edit or
    :data:`BUFFER_VERSION` bump (see :func:`_assembly_fingerprint`)
    re-renders everything. Unchanged chapters skip."""
    narrator = cast.get(NARRATOR) if isinstance(cast, dict) else None
    voice = narrator.get("voice") if isinstance(narrator, dict) else None
    speed = narrator.get("speed") if isinstance(narrator, dict) else None
    try:
        narrator_speed = float(speed if speed is not None else 1.0)
    except (TypeError, ValueError):
        narrator_speed = 1.0
    plan = resolve_chapter(
        cast if isinstance(cast, dict) else {},
        chapter,
        narrator_voice=voice if isinstance(voice, str) and voice.strip() else "narrator",
        narrator_speed=narrator_speed,
        narrator_engine=(
            _entry_engine(narrator) if isinstance(narrator, dict) else NARRATOR_ENGINE
        ),
        emotion=emotion,
    )
    by_sid = {s.sid: s for s in chapter.sentences_in_order()}
    voices = [
        [
            sid,
            resolved.character,
            resolved.engine,
            resolved.voice,
            resolved.speed,
            by_sid.get(sid).kind if by_sid.get(sid) is not None else "narration",
            by_sid.get(sid).split_pair if by_sid.get(sid) is not None else None,
            resolved.gain,
        ]
        for sid, resolved in plan.items()
    ]
    blocks = [[block.id, block.type, block.level, block.text] for block in chapter.blocks or []]
    changes = {}
    if narration.profile != "default":
        changes["pauses"] = vars(PROFILES[narration.profile])
    if narration.rules:
        spoken = [
            [sid, text] for sid, s in by_sid.items() if (text := narration.spoken(s.text)) != s.text
        ]
        if spoken:
            changes["spoken"] = spoken
    return {
        **changes,
        "voices": voices,
        "pitch": VOICE_PITCH,
        "engine_versions": {
            name: (engine.engine_version if engine is not None else "unknown")
            for name, engine in engines.items()
            if name in {voice.engine for voice in plan.values()}
        },
        "assembly": _assembly_fingerprint(codec),
        "title": chapter.title,
        "blocks": blocks,
    }


def _sentence_key(
    sentence: Sentence,
) -> tuple[int, str, str, tuple[tuple[int, int, str], ...], int | None]:
    """Identity of one script sentence for the up-to-date check (text and
    spans included: both flow into the chapter JSON the bundle ships).

    ``kind``/``split_pair`` are intentionally NOT part of this key: render
    JSON is written without draft fields (see ``Sentence.to_dict``), so
    the stored side could never match them. Assembly inputs ride in the
    render fingerprint instead (``_fingerprint`` voices carry
    ``kind``/``split_pair`` per sentence). CP6 ``page`` IS part of the key:
    provenance flows into the shipped JSON (and the writer's ``pages``
    marks), so a page-only change must re-render, never reuse stale timing.
    """
    spans = tuple((s.start, s.end, s.style) for s in sentence.spans)
    return (sentence.sid, sentence.speaker, sentence.text, spans, sentence.page)


def chapter_up_to_date(
    script_chapter: ChapterFile,
    render_json: Path | str,
    render_mp3: Path | str,
    fingerprint: dict[str, Any],
    *,
    expected_silence: dict[str, int] | None = None,
    evidence: ChapterProbe | None = None,
) -> ChapterFile | None:
    """Return the stored timed chapter when the render artifacts are fresh.

    Fresh means: the render JSON parses with the same chapter number, the
    same sentence sequence (sid/speaker/text/spans, see
    :func:`_sentence_key`) as ``script_chapter``,
    a positive duration, and the stored fingerprint equals ``fingerprint``
    (per-chapter: title, block structure, cast voices/speeds plus
    kind/split_pair, pitch,
    engine version, assembly version); plus the rendered audio exists with an
    ffprobe duration within 50 ms of the stored duration and intact
    constant-bitrate frames. ANY deviation (missing/corrupt files,
    title/text/cast/engine/assembly edits, duration drift, torn MP3 with
    broken CBR frames) returns ``None`` -> re-render.
    """
    json_path, audio_path = Path(render_json), Path(render_mp3)
    if not (json_path.is_file() and audio_path.is_file()):
        return None
    try:
        raw = _read_json(json_path)
        if not isinstance(raw, dict) or raw.get(RENDER_FINGERPRINT_KEY) != fingerprint:
            return None
        if raw.get("fallback_silence_ms") != (expected_silence or {}):
            return None
        for issue in raw.get("speech_issues", []):
            work = json_path.parent.parent.parent
            if not review.preview_path(work, issue["id"]).is_file():
                return None
            if not issue["retried"] and review.retry_dir(work, issue["request"]).exists():
                return None
        chapter = ChapterFile.from_dict(raw)
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        return None
    if (
        chapter.chapter != script_chapter.chapter
        or not isinstance(chapter.duration_ms, int)
        or isinstance(chapter.duration_ms, bool)
        or chapter.duration_ms <= 0
    ):
        return None
    if chapter.blocks is None or script_chapter.blocks is None:
        return None
    sentences = chapter.sentences_in_order()
    stored = [_sentence_key(s) for s in sentences]
    current = [_sentence_key(s) for s in script_chapter.sentences_in_order()]
    if not current or stored != current:
        return None
    validation = ValidationResult()
    validate_sentence_timings(json_path.name, chapter, sentences, validation)
    if not validation.ok:
        return None
    try:
        digest = sha256_of_file(audio_path)
        if raw.get("audio_sha256") != digest:
            return None
        probe = (
            evidence.measure(audio_path, digest) if evidence else probe_audio_ffprobe(audio_path)
        )
    except (AudioProbeError, OSError):
        return None
    if probe.duration_ms is None:
        return None
    expected_codec = "opus" if audio_path.suffix == ".ogg" else "mp3"
    if getattr(probe, "codec", expected_codec) != expected_codec:
        return None
    if not getattr(probe, "cbr_frames", None):
        # Truncated/torn MP3s keep the header duration but break frame
        # uniformity (the bundle validator rejects them for the same reason).
        # A missing/None attribute (e.g. an older probe object without the
        # gate) also means "not known-CBR" -> re-render, never abort.
        return None
    if abs(probe.duration_ms - chapter.duration_ms) > DURATION_TOLERANCE_MS:
        return None
    return chapter


def _with_timings(chapter: ChapterFile, timings: list[Any], duration_ms: int) -> ChapterFile:
    """Copy ``chapter`` blocks, filling sentence timings in document order.

    Draft fields (``kind``/``confidence``/``quote``/``split_pair``) and CP6
    ``page`` ride along untouched: assembly reads ``kind``/``split_pair``
    off the script sentences, and the timed copy stays faithful to them
    (the bundle dict still excludes draft fields but includes ``page`` —
    spec v1.1, see ``Sentence.to_dict``). New timed chapters are
    ``spec_version`` "1.1" (readers accept "1.0" and "1.1").
    """
    timing_iter = iter(timings)
    blocks: list[Block] = []
    for block in chapter.blocks or []:
        sentences = [
            Sentence(
                sid=s.sid,
                speaker=s.speaker,
                start_ms=t.start_ms,
                end_ms=t.end_ms,
                text=s.text,
                spans=list(s.spans),
                kind=s.kind,
                confidence=s.confidence,
                quote=dict(s.quote) if s.quote is not None else None,
                split_pair=s.split_pair,
                page=s.page,
            )
            for s, t in zip(block.sentences, [next(timing_iter) for _ in block.sentences])
        ]
        blocks.append(
            Block(
                id=block.id,
                type=block.type,
                level=block.level,
                text=block.text,
                sentences=sentences,
            )
        )
    return ChapterFile(
        spec_version="1.1",
        chapter=chapter.chapter,
        title=chapter.title,
        duration_ms=duration_ms,
        blocks=blocks,
        pages=list(chapter.pages) if chapter.pages is not None else None,
    )


def _write_json(path: Path, data: dict[str, Any]) -> None:
    """Write UTF-8 JSON deterministically (sorted keys, trailing newline)."""
    path.parent.mkdir(parents=True, exist_ok=True)
    # newline="\n": chapter JSON joins the bundle, whose spec mandates \n.
    path.write_text(
        json.dumps(data, ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n",
        encoding="utf-8",
        newline="\n",
    )


def remove_stale_chapter_files(directory: Path | str, keep: int, suffix: str) -> list[Path]:
    """Delete ``chNNN<suffix>`` files in ``directory`` with index > ``keep``.

    Used after rendering (and after writing the bundle) so a rerun with
    fewer chapters leaves no orphaned audio/text files. Only exact
    ``ch<digits>`` stems match; anything else is left alone. Missing
    directories are a no-op. Returns the removed paths, sorted.
    """
    folder = Path(directory)
    if not folder.is_dir():
        return []
    removed: list[Path] = []
    for path in sorted(folder.glob(f"*{suffix}")):
        if not path.is_file() or path.suffix != suffix:
            continue
        match = _CHAPTER_STEM_RE.match(path.stem)
        if match is None:
            continue
        if int(match.group(1)) > int(keep):
            path.unlink()
            removed.append(path)
    return removed


def compare_bundles(first: Path | str, second: Path | str) -> list[str]:
    """Diff two bundle dirs under the identical-bundle definition.

    Returns one line per difference; ``[]`` means byte-identical EXCEPT
    ``manifest.json``'s ``created_at`` (which differs by design — UTC now
    at write time — so it is compared with that key ignored). File sets
    must match exactly; every other file, including MP3s and chapter JSON,
    must be byte-identical. Sorted for determinism.
    """
    root_a, root_b = Path(first), Path(second)
    files_a = {p.relative_to(root_a).as_posix() for p in root_a.rglob("*") if p.is_file()}
    files_b = {p.relative_to(root_b).as_posix() for p in root_b.rglob("*") if p.is_file()}
    diffs = [f"only in {root_a}: {name}" for name in sorted(files_a - files_b)]
    diffs += [f"only in {root_b}: {name}" for name in sorted(files_b - files_a)]
    for name in sorted(files_a & files_b):
        data_a = (root_a / name).read_bytes()
        data_b = (root_b / name).read_bytes()
        if name == "manifest.json":
            try:
                json_a = json.loads(data_a.decode("utf-8"))
                json_b = json.loads(data_b.decode("utf-8"))
            except (UnicodeDecodeError, ValueError):
                if data_a != data_b:
                    diffs.append(f"{name}: bytes differ (unparseable JSON)")
                continue
            json_a.pop("created_at", None)
            json_b.pop("created_at", None)
            if json_a != json_b:
                diffs.append(f"{name}: differs (ignoring created_at)")
            continue
        if data_a != data_b:
            diffs.append(f"{name}: bytes differ")
    return sorted(diffs)


def _append_log(work_dir: Path, lines: list[str]) -> None:
    """Append timestamped ``lines`` to ``scribe.log`` (several blocks per run)."""
    stamp = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
    text = "".join(f"[{stamp}] {line}\n" for line in lines)
    with open(work_dir / LOG_FILENAME, "a", encoding="utf-8") as handle:
        handle.write(text)


def format_summary(result: BuildResult) -> str:
    """Human-readable totals for :class:`BuildResult` (printed by the CLI).

    The ``cached``/``rendered`` sentence-audio counts cover this run's
    renders only: skipped (up-to-date) chapters add no synth calls, so
    they contribute neither hits nor misses.
    """
    audio_s = result.total_audio_ms / 1000.0
    lines = [
        f"bundle: {result.bundle_dir} ({result.chapters_total} chapters)",
        f"rendered: {result.rendered}, skipped: {result.skipped}, failed: {len(result.failed)}",
        f"sentence audio (this run's renders only): {result.cache_hits} cached, "
        f"{result.cache_misses} rendered",
        f"total audio: {format_duration(audio_s)} ({result.total_audio_ms} ms)",
        f"wall time: {result.wall_seconds:.1f} s",
        f"real-time factor: {result.rtf:.2f}x",
        f"scribe.log: {result.log_path}",
    ]
    if result.is_range:
        lines.insert(
            1,
            f"range: source chapters {format_range_compact(result.selected_chapters)} "
            f"-> bundle 1..{result.chapters_total}",
        )
    if result.page_resolution:
        lines.append(result.page_resolution)
    for index, sids in sorted(result.omitted_sentences.items()):
        lines.append(
            f"chapter {index}: fallback silence for sentence IDs {', '.join(map(str, sids))}"
        )
    return "\n".join(lines)


def format_plan(plan: PlanResult) -> str:
    """Human-readable preflight for :class:`PlanResult` (``--plan`` output)."""
    lines = [
        f"book id: {plan.book_id}",
        f"title: {plan.title}",
        f"chapters: {plan.source_chapters_total} total, "
        f"{len(plan.selected_chapters)} selected "
        f"({format_range_compact(plan.selected_chapters) if plan.is_range else 'full book'})",
        f"chapters cached: {plan.cached_chapters}, to render: {plan.to_render_chapters}",
        f"sentences cached: {plan.cached_sentences}, to render: {plan.to_render_sentences}",
    ]
    if plan.estimated_seconds is None:
        lines.append("estimate: unknown (no recent RTF data; render once to calibrate)")
    else:
        lines.append(
            f"estimate: ~{format_duration(plan.estimated_seconds)} "
            f"({plan.estimated_seconds:.0f} s at {plan.rtf_used:.2f}x RTF, "
            f"last {PLAN_RTF_WINDOW} chapters)"
        )
    if plan.page_resolution:
        lines.append(plan.page_resolution)
    if plan.is_range:
        lines.append(
            "range bundle: chapters renumbered 1.."
            f"{len(plan.selected_chapters)} with source_index, "
            "range-aware id (full rebuilds keep the existing id)"
        )
    return "\n".join(lines)


def plan_build(
    source: Path | str,
    *,
    work_root: Path | str = Path(".scribe"),
    chapters: str | None = None,
    pages: str | None = None,
    engine: TTSEngine | None = None,
    extra_engines: dict[str, TTSEngine] | None = None,
    models_dir: Path | str = Path("models"),
    device: str = "auto",
    force_chapters: Any = None,
    emotion: str = "off",
    codec: str = "mp3",
) -> PlanResult:
    """Dry run: cached vs to-render counts plus a time estimate (no audio).

    Computes per-chapter fingerprints (needs the cast plus the engine
    version, but never synthesizes) and calls :func:`chapter_up_to_date`
    for each selected chapter. No render files are written, no bundle is
    produced, no lock is taken. The estimate divides to-render audio by the
    recent RTF (see :func:`_recent_rtf`); to-render audio for uncached
    chapters is approximated from draft text (chars / 15 per second, the
    same heuristic as ``draft_report.md``) when no timing exists yet, else
    from the stored render duration when present but stale? Simpler and
    documented: estimate from sentence counts via the draft heuristic
    (chars/15) divided by 1.0 when no RTF history, else by recent RTF.
    Actually implemented: estimate = (to_render_chars / 15) / 1.0? No:
    audio estimate is chars/15 seconds of AUDIO; wall estimate is audio /
    RTF. When no RTF history, wall estimate is unknown (None).

    :param force_chapters: ``--force-chapters`` spec; listed chapters count
        as to-render regardless of the resume cache (mirrors
        :func:`run_build`).
    :raises BuildError: bad selection (same shapes as :func:`run_build`).
    """
    from text.cast import read_cast as _read_cast

    if codec not in encode_mod.AUDIO_SUFFIX:
        raise BuildError("codec must be mp3 or opus")
    script = ensure_script(source, work_root=work_root)
    normalized_device = str(device or "auto").strip().lower()
    if normalized_device not in ("auto", "cpu", "cuda"):
        raise BuildError(f"device: bad-device: {device!r} must be one of ['auto', 'cpu', 'cuda']")
    selected, resolution = _resolve_selection(
        script.chapters, chapters_spec=chapters, pages_spec=pages
    )
    is_range = selected != list(range(1, len(script.chapters) + 1))
    work_dir = script.work_dir
    try:
        cast = _read_cast(work_dir / CAST_FILENAME)
    except (OSError, ValueError) as exc:
        raise BuildError(f"{CAST_FILENAME}: cannot read cast: {exc}") from exc
    engines = _resolve_engines(
        cast,
        engine,
        extra_engines,
        models_dir,
        normalized_device,
        strict=False,
    )
    if not any(engines.values()):
        # Plan needs only engine versions for fingerprints; no usable
        # engine at all means every chapter counts as to-render (counts
        # still correct, estimate may be None).
        engines = {}

    narration = Narration.load(work_dir)
    forced_set = _parse_forced_chapters(force_chapters, len(script.chapters))

    width = 4 if len(script.chapters) > 999 else 3
    cached_ch = to_render_ch = 0
    cached_sent = to_render_sent = 0
    to_render_chars = 0
    render = _render_dir(work_dir, codec)
    for chapter in script.selected(selected):
        stem = f"ch{chapter.chapter:0{width}d}"
        audio_path = render / "audio" / f"{stem}{encode_mod.AUDIO_SUFFIX[codec]}"
        json_path = render / "text" / f"{stem}.json"
        fingerprint: dict[str, Any] | None = None
        if engines:
            try:
                fingerprint = _fingerprint(
                    cast, engines, chapter, emotion=emotion, narration=narration, codec=codec
                )
            except Exception:
                fingerprint = None
        hit = None
        if chapter.chapter in forced_set:
            hit = None
        elif fingerprint is not None:
            try:
                hit = chapter_up_to_date(chapter, json_path, audio_path, fingerprint)
            except Exception:
                hit = None
        sentences = chapter.sentences_in_order()
        if hit is not None:
            cached_ch += 1
            cached_sent += len(sentences)
        else:
            to_render_ch += 1
            to_render_sent += len(sentences)
            to_render_chars += sum(len(s.text.strip()) for s in sentences)
    rtf = _recent_rtf(work_dir)
    estimated: float | None = None
    if to_render_sent and rtf:
        # Draft heuristic: chars/15 = audio seconds; wall = audio / RTF.
        audio_s = to_render_chars / 15.0
        estimated = audio_s / rtf if rtf > 0 else None
    return PlanResult(
        book_id=(book_id_for_range(script.sha256, selected) if is_range else script.book_id),
        title=script.title,
        work_dir=work_dir,
        source_chapters_total=len(script.chapters),
        selected_chapters=selected,
        cached_chapters=cached_ch,
        to_render_chapters=to_render_ch,
        cached_sentences=cached_sent,
        to_render_sentences=to_render_sent,
        estimated_seconds=estimated,
        rtf_used=rtf,
        page_resolution=resolution,
        is_range=is_range,
    )


#: Chapters rendered at once per ``--render-speed`` tier. ``fast`` is the
#: RT1 measured knee: 8 workers gave 3.9x where 12 gave 3.3x and took 4.4 of
#: 6 GB VRAM, so its cap is 8 rather than the 12 the tier ceiling allows.
RENDER_SPEED_WORKERS = {"slow": 1, "balanced": 4}


def workers_for_speed(speed: str) -> int:
    """Chapter worker count for a ``--render-speed`` tier.

    ``slow`` = 1 (today's serial render), ``balanced`` = 4, ``fast`` = the
    RT1 knee, at most 8 and at least 2. The CLI owns the tier names; the
    library only ever sees the resolved count on ``run_build(workers=...)``.
    """
    tier = str(speed or "").strip().lower()
    if tier == "fast":
        return min(8, max(2, (os.cpu_count() or 2) - 1))
    try:
        return RENDER_SPEED_WORKERS[tier]
    except KeyError:
        raise BuildError(
            f"render-speed: bad-speed: {speed!r} must be one of ['slow', 'balanced', 'fast']"
        ) from None


class StageTimes:
    """Wall-clock seconds per named stage for one build.

    Chapter worker and encode threads add to it through :meth:`timed` or
    :meth:`add`; the lock keeps concurrent updates from being lost. Each
    build makes its own instance, so two builds in one process never share
    totals.
    """

    def __init__(self, stages: Collection[str]) -> None:
        self._lock = threading.Lock()
        self._totals = {name: 0.0 for name in stages}

    @contextmanager
    def timed(self, stage: str) -> Iterator[None]:
        started = time.monotonic()
        try:
            yield
        finally:
            self.add(stage, time.monotonic() - started)

    def add(self, stage: str, seconds: float) -> None:
        with self._lock:
            self._totals[stage] += seconds

    def snapshot(self) -> dict[str, float]:
        with self._lock:
            return dict(self._totals)


def run_build(
    source: Path | str,
    *,
    work_root: Path | str = Path(".scribe"),
    out_dir: Path | str | None = None,
    bundle_root: Path | str = "bundles",
    engine: TTSEngine | None = None,
    extra_engines: dict[str, TTSEngine] | None = None,
    models_dir: Path | str = Path("models"),
    strict: bool = False,
    review_speech: bool = False,
    mode: str = "throughput",
    position: int | None = None,
    preview_dir: Path | None = None,
    fail_after: int | None = None,
    workers: int = 1,
    worker_threads: int = 1,
    show_progress: bool = True,
    chapters: str | None = None,
    pages: str | None = None,
    device: str = "auto",
    progress_listener: Callable[[dict[str, Any]], None] | None = None,
    stop_event: Any | None = None,
    stop_file: Path | str | None = None,
    force_chapters: Any = None,
    orchestration: str = "python",
    emotion: str = "off",
    rust_workers: int | None = None,
    engine_auto: bool = False,
    codec: str = "mp3",
    omit_source: bool = False,
) -> BuildResult:
    """Render ``source`` EPUB or PDF to a validated bundle; return the totals.

    Runs ``draft`` first when the work folder lacks a fresh script
    (:func:`ensure_script`), renders chapter by chapter with resume
    (:func:`chapter_up_to_date`), cleans orphaned chapters, writes the
    bundle via the SW8 writer (which validates), appends ``scribe.log``,
    and returns :class:`BuildResult` (totals + real-time factor).

    UI1 additions (library only, CLI outputs identical for existing cases):
    chapter selection (``chapters``/``pages``), ``device``, progress
    ``progress_listener`` (the CLI Rich bar is one such listener),
    cooperative ``stop_event`` (checked at sentence boundaries; partial
    chapter files removed so resume re-renders fully), per-book lock file,
    and range-aware bundle ids (D7: full keeps the existing id).

    :param source: EPUB or PDF file to build from.
    :param work_root: work folder root (``<work_root>/<book-id>/`` holds
        script, cast, cache, render output and ``scribe.log``).
    :param out_dir: bundle root; defaults to ``bundles/<book-id>`` (full)
        or ``bundles/<range-id>`` (range).
    :param engine: TTS engine; ``None`` builds the Kokoro engine from
        ``models_dir`` (honoring ``device``). Tests inject a fake.
    :param extra_engines: additional engines by id (``{"piper": ...}``);
        ``None`` constructs a needed Piper engine from ``models_dir``.
        Tests inject fakes here for mixed-engine casts.
    :param strict: abort the whole build on the first chapter error.
    :param mode: throughput, listen or continue.
    :param position: preferred selected source chapter for continue mode.
    :param preview_dir: optional job folder for private playback state.
    :param review_speech: hold export while selected sentences need review.
        Non-strict renders every remaining chapter first, then raises
        :class:`BuildError` listing all failures (no bundle either way —
        gaps cannot be represented, so the failure is recorded instead).
    :param fail_after: test-only kill simulation — raise
        :class:`BuildError` after this many chapters render in this run
        (``None``/``<1`` disables). A real SIGKILL writes nothing; this
        hook logs its abort line, so it is louder, not quieter.
    :param workers: chapters to render at once (``>1`` renders chapters in
        parallel threads that share one engine; sentence order inside a
        chapter is unchanged, so timings, sentence cache reuse and bundle
        bytes do not move). ``1`` is the serial path. The CLI maps
        ``--render-speed`` onto this; see ``workers_for_speed``.
    :param worker_threads: threads per Rust worker process (1..8); only
        read with ``orchestration="rust"``.
    :param show_progress: ``rich`` chapter bar with ETA (off in tests).
        Implemented as a :class:`progress.RichProgressListener` (same
        columns/wording as before); combined with ``progress_listener``
        via fanout when both are given.
    :param chapters: UI1 ``--chapters`` spec (``"3-5,7"``); ``None`` = all.
    :param pages: UI1 ``--pages`` spec for PDFs (resolves to covering
        chapters); mutually exclusive with ``chapters``.
    :param device: UI1 ``--device`` (``auto``/``cpu``/``cuda``).
    :param progress_listener: optional callable receiving event dicts
        (see :mod:`progress`); called at sentence/chapter boundaries.
    :param stop_event: optional ``threading.Event`` (or any object with
        ``is_set()``); when set, the build stops at the next sentence
        boundary, cleans the partial chapter, and raises
        :class:`BuildStoppedError`.
    :param stop_file: optional cross-process stop sentinel (UI4 pause):
        when the path exists, the build stops at the next sentence
        boundary exactly like ``stop_event`` (partial chapter cleaned,
        :class:`BuildStoppedError`). The file is never created or deleted
        here; the job manager creates it to request a graceful stop and
        removes it before a resume. Checked alongside ``stop_event``.
    :param force_chapters: ``--force-chapters`` spec (``"5,10"`` or an
        iterable of source chapter numbers); listed chapters bypass the
        resume-cache read and re-render, other chapters stay cached. The
        shared sentence-audio cache is never deleted. ``None`` = normal
        resume.
    :param orchestration: ``"python"`` (default) synthesises in this process;
        ``"rust"`` first fills the sentence cache through the Rust
        orchestrator (``rust_engine``) for chapters resume would render, then
        assembles here exactly as usual. Same cache files either way.
    :param rust_workers: Rust worker processes for ``orchestration="rust"``;
        ``None`` uses ``workers``. ``workers`` then sizes only the chapter stage.
    :param engine_auto: True when the engine was chosen by ``--engine auto``. A
        rust failure then logs one line and renders the rest in python; an
        explicit rust run still raises :class:`BuildError`. A stop never falls back.
    :raises BuildError: missing source, bad cast, bad selection/device,
        work-lock held, chapter failure(s), strict abort, simulated kill.
    :raises BuildStoppedError: cooperative stop (subclass of BuildError).
    :raises draft.DraftError: re-drafting a stale script failed.
    :raises bundle.writer.BundleWriteError: the written bundle failed validation.
    """
    from lock import WorkLockError, acquire_work_lock

    if codec not in encode_mod.AUDIO_SUFFIX:
        raise BuildError("codec must be mp3 or opus")
    if not isinstance(omit_source, bool):
        raise BuildError("omit_source must be a boolean")
    if codec == "opus" and preview_dir is not None:
        raise BuildError("live preview requires MP3")

    def _stopped() -> bool:
        try:
            if stop_event is not None and stop_event.is_set():
                return True
        except Exception:
            pass
        if stop_file is not None:
            try:
                if Path(stop_file).exists():
                    return True
            except OSError:
                pass
        return False

    wall_start = time.monotonic()
    # Selection parsing needs the script; ensure_script may draft (which
    # takes the same per-book lock — same-PID re-entry is allowed, so take
    # our lock AFTER the script is fresh to keep the work_dir stable, then
    # hold it for render+write). Compute the book work_dir first without
    # holding (cheap hash), then lock, then ensure fresh under lock.
    prelim_id: str | None = None
    try:
        prelim_id, _ = book_id_for_file(Path(source))
    except OSError:
        prelim_id = None
    lock: Any = None
    if prelim_id is not None:
        try:
            lock = acquire_work_lock(Path(work_root) / prelim_id, cmd="build")
        except WorkLockError as exc:
            raise BuildError(str(exc)) from exc
        except OSError as exc:
            raise BuildError(
                f"{Path(work_root) / prelim_id}: cannot write work folder: {exc}"
            ) from exc
    try:
        result = _run_build_locked(
            source,
            codec=codec,
            omit_source=omit_source,
            work_root=work_root,
            out_dir=out_dir,
            bundle_root=bundle_root,
            engine=engine,
            extra_engines=extra_engines,
            models_dir=models_dir,
            strict=strict,
            review_speech=review_speech,
            mode=mode,
            position=position,
            preview_dir=preview_dir,
            fail_after=fail_after,
            workers=workers,
            worker_threads=worker_threads,
            show_progress=show_progress,
            chapters=chapters,
            pages=pages,
            device=device,
            progress_listener=progress_listener,
            stop_event=stop_event,
            wall_start=wall_start,
            stopped_fn=_stopped,
            force_chapters=force_chapters,
            orchestration=orchestration,
            emotion=emotion,
            rust_workers=rust_workers,
            engine_auto=engine_auto,
        )
    finally:
        if lock is not None:
            try:
                lock.release()
            except Exception:
                pass
    enforce_budget(Path(work_root))
    return result


def _run_build_locked(
    source: Path | str,
    *,
    work_root: Path | str,
    out_dir: Path | str | None,
    bundle_root: Path | str,
    engine: TTSEngine | None,
    extra_engines: dict[str, TTSEngine] | None,
    models_dir: Path | str,
    strict: bool,
    review_speech: bool,
    mode: str,
    position: int | None,
    preview_dir: Path | None,
    fail_after: int | None,
    workers: int,
    worker_threads: int = 1,
    show_progress: bool,
    chapters: str | None,
    pages: str | None,
    device: str,
    progress_listener: Callable[[dict[str, Any]], None] | None,
    stop_event: Any | None,
    wall_start: float,
    stopped_fn: Callable[[], bool],
    force_chapters: Any = None,
    orchestration: str = "python",
    emotion: str = "off",
    rust_workers: int | None = None,
    engine_auto: bool = False,
    codec: str = "mp3",
    omit_source: bool = False,
) -> BuildResult:
    """Inner build (lock already held); see :func:`run_build`."""
    from progress import FanoutProgress, RichProgressListener, make_event

    stage_times = StageTimes(
        (
            "draft",
            "phonemize",
            "inference",
            "assemble",
            "encode",
            "cache_read",
            "cache_write",
            "synth_total",
            "total",
        )
    )
    with stage_times.timed("draft"):
        script = ensure_script(source, work_root=work_root)
    all_chapters = script.chapters
    work_dir = script.work_dir
    # UI1 device shape check first (invalid names fail even with an
    # injected fake engine; CUDA availability is checked at creation).
    normalized_device = str(device or "auto").strip().lower()
    if normalized_device not in ("auto", "cpu", "cuda"):
        raise BuildError(f"device: bad-device: {device!r} must be one of ['auto', 'cpu', 'cuda']")
    if workers < 1:
        raise BuildError(f"workers: bad-workers: {workers!r} must be >= 1")
    selected, page_resolution = _resolve_selection(
        all_chapters, chapters_spec=chapters, pages_spec=pages
    )
    is_range = selected != list(range(1, len(all_chapters) + 1))
    narration = Narration.load(work_dir)
    order = playback_order(selected, mode, position)
    render_chapters = list(script.selected(order))
    width = 4 if len(all_chapters) > 999 else 3
    playback = Playback(preview_dir, work_dir, order, width)
    # Force-chapters: bypass the resume-cache read for these source chapters.
    forced_chapters_set = _parse_forced_chapters(force_chapters, len(all_chapters))
    bundle_id = book_id_for_range(script.sha256, selected) if is_range else script.book_id

    cast_path = work_dir / CAST_FILENAME
    try:
        cast = read_cast(cast_path)
    except (OSError, ValueError) as exc:
        raise BuildError(f"{cast_path.name}: cannot read cast: {exc}") from exc

    with span("model"):
        engines = _resolve_engines(
            cast,
            engine,
            extra_engines,
            models_dir,
            normalized_device,
            strict=True,
        )
    # Synthesis routes per sentence through ``engines`` (a piper-only cast
    # needs no Kokoro); the log line below lists every used engine version.

    # Validate each entry against its own engine's real voice list, not a
    # synthetic set. Unknown voices fail the build here with file plus key
    # plus rule errors. When an engine exposes no voice list (``voices is
    # None``), validation checks shape only (non-empty voice strings).
    kokoro_list, per_engine_lists = _voice_lists(engines)
    cast_errors = validate_cast(
        cast,
        source=CAST_FILENAME,
        known_voices=kokoro_list,
        known_voices_per_engine=per_engine_lists,
    )
    if cast_errors:
        raise BuildError("; ".join(cast_errors))
    voice, speed, narrator_engine = _narrator_entry(cast_path)

    cache_dir = work_dir / CACHE_DIRNAME
    render = _render_dir(work_dir, codec)
    suffix = encode_mod.AUDIO_SUFFIX[codec]
    render_audio = render / "audio"
    render_text = render / "text"
    render_audio.mkdir(parents=True, exist_ok=True)
    render_text.mkdir(parents=True, exist_ok=True)

    # Render orphan cleanup up front (not after the loop): a shorter script
    # must not leave stale chNNN files behind even when this run aborts.
    # UI1: keep is the FULL chapter count (range builds must not delete
    # unselected chapters' render files; they are resume cache).
    stale_render = remove_stale_chapter_files(render_audio, len(all_chapters), suffix)
    stale_render += remove_stale_chapter_files(render_text, len(all_chapters), ".json")

    # Progress: the CLI Rich bar is one listener implementation (same
    # columns/wording as before); fan out to the caller's listener when
    # both are present so numbers stay identical.
    rich_bar = RichProgressListener(total=len(render_chapters), enabled=show_progress)
    if progress_listener is not None and show_progress:
        listener: Callable[[dict[str, Any]], None] | None = FanoutProgress(
            rich_bar, progress_listener
        )
    elif progress_listener is not None:
        listener = FanoutProgress(progress_listener)
        # Still record Rich events disabled (for tests asserting parity).
        rich_bar.enabled = False
    else:
        listener = rich_bar if show_progress else None
    # When neither sink is enabled, use a null recorder so sentence counts
    # stay testable without terminal output.
    null_events: list[dict[str, Any]] = []

    def _emit(event: dict[str, Any]) -> None:
        if listener is not None:
            listener(event)
        else:
            null_events.append(dict(event))
        # Disabled Rich bar still records for parity tests.
        if listener is not rich_bar and show_progress is False and rich_bar.enabled is False:
            rich_bar.events.append(dict(event))

    # One lock guards the cumulative event counters plus the listener, and
    # one guards scribe.log: workers emit and log concurrently, and the Rich
    # bar plus the JSONL tail must still see monotonic totals.
    emit_lock = threading.Lock()
    log_lock = threading.Lock()
    totals = {"cached": 0, "rendered": 0, "audio_ms": 0}

    written = 0

    def _log_now() -> None:
        """Append the log lines not written yet (workers may call this at once).

        Every worker that notices a stop calls this on its way out; writing the
        tail only keeps one copy of each line however many of them do.
        """
        nonlocal written
        with log_lock:
            start = written
            pending = log_lines[start:]
            written = start + len(pending)
            if pending:
                _append_log(work_dir, pending)

    def _emit_sentence(
        chapter_index: int, sentence: Sentence, stats: CacheStats, hits0: int, misses0: int
    ) -> None:
        """Cumulative sentence event (counted as the sentence completes).

        The deltas against the pre-synth counters are the chapter's live
        hits/misses, so the totals are identical to the old ``cum_* +
        chapter_stats`` arithmetic, only counted per sentence instead of per
        chapter (which is what makes several workers' events add up).
        """
        with emit_lock:
            totals["cached"] += stats.hits - hits0
            totals["rendered"] += stats.misses - misses0
            _emit(
                make_event(
                    "sentence",
                    chapter=chapter_index,
                    sid=sentence.sid,
                    cached=totals["cached"],
                    rendered=totals["rendered"],
                    audio_ms=totals["audio_ms"],
                    wall_s=time.monotonic() - wall_start,
                )
            )

    def _emit_chapter(name: str, chapter_index: int, title: str, audio_ms: int) -> None:
        """Chapter event; ``audio_ms`` is this chapter's own duration."""
        with emit_lock:
            totals["audio_ms"] += audio_ms
            _emit(
                make_event(
                    name,
                    chapter=chapter_index,
                    cached=totals["cached"],
                    rendered=totals["rendered"],
                    audio_ms=audio_ms,
                    wall_s=time.monotonic() - wall_start,
                )
                | {"title": title, "chapters_total": len(render_chapters)}
            )

    issues = {index: [] for index in selected}
    engine_versions = {name: engine.engine_version for name, engine in engines.items() if engine}
    has_retries = (work_dir / "speech" / "retry").exists()

    def _spoken(sentence: Sentence) -> Sentence:
        text = narration.spoken(sentence.text)
        return sentence if text == sentence.text else replace(sentence, text=text)

    def _request(index: int, sentence: Sentence, resolved: ResolvedVoice) -> str:
        return review.request_id(
            index, sentence, resolved, engine_versions[resolved.engine], VOICE_PITCH
        )

    def _synth_fn(
        plan: dict[int, ResolvedVoice],
        stats: CacheStats,
        chapter_index: int,
    ) -> Callable[[Sentence, Path | None], np.ndarray]:
        def _synth(sentence: Sentence, retry: Path | None) -> np.ndarray:
            if stopped_fn():
                raise BuildStoppedError(
                    f"build: stopped: cooperative stop at chapter {chapter_index} "
                    f"sentence {sentence.sid} (partial chapter cleaned; resume re-renders)"
                )
            resolved = plan[sentence.sid]
            synth_engine = engines.get(resolved.engine)
            if synth_engine is None:
                raise BuildError(
                    f"build: no {resolved.engine} engine for "
                    f"{resolved.character} (sentence {sentence.sid})"
                )
            if retry is not None:
                return review.replacement(
                    retry,
                    synth_engine,
                    sentence.text,
                    resolved,
                    VOICE_PITCH,
                    stats,
                    stage_times.timed,
                )
            audio = get_or_synth(
                synth_engine,
                sentence.text,
                resolved.voice,
                resolved.speed,
                VOICE_PITCH,
                cache_dir,
                stats=stats,
                timer=stage_times.timed,
            )
            return np.asarray(audio, dtype=np.float32)

        return _synth

    versions = ", ".join(
        f"{name}={engine.engine_version if engine is not None else 'unknown'}"
        for name, engine in engines.items()
    )
    log_lines = [
        f"build start: book {script.book_id} source {Path(source).name} "
        f"strict={strict} workers={workers} chapters={len(all_chapters)} "
        f"selected={(format_range_compact(selected) if is_range else 'all')} "
        f"bundle_id={bundle_id} device={device}",
        f"script: {'redrafted' if script.redrafted else 'fresh'} ({len(all_chapters)} chapters)",
        f"cast: narrator voice={voice} speed={speed} engine={narrator_engine} ({versions})",
    ]
    if page_resolution:
        log_lines.append(page_resolution)

    timed: dict[int, ChapterFile] = {}
    audio_paths: dict[int, Path] = {}
    plans: dict[int, dict[int, ResolvedVoice]] = {}
    chapter_audio_ms: dict[int, int] = {}
    rendered = skipped = 0
    rendered_this_run = 0
    cache_hits = cache_misses = 0
    failed: list[int] = []
    omitted_sentences: dict[int, list[int]] = {}
    failure_reasons: dict[int, str] = {}
    stats_entries: list[dict[str, Any]] = []

    hook = fail_after if fail_after is not None and fail_after >= 1 else None

    encoders = 2
    encode_pool = ThreadPoolExecutor(max_workers=encoders)
    encode_slots = threading.BoundedSemaphore(encoders)
    probes = {index: ChapterProbe() for index in selected}

    def _up_to_date(chapter: ChapterFile) -> ChapterFile | None:
        """The finished chapter on disk when resume can skip it, else ``None``.

        Shared by the Rust-manifest builder and :func:`_render_chapter` so
        the orchestrator never re-synthesises a chapter resume will skip.
        """
        index = chapter.chapter
        if index in forced_chapters_set:
            return None
        stem = f"ch{index:0{width}d}"
        with span("validation", chapter=index):
            hit = chapter_up_to_date(
                chapter,
                render_text / f"{stem}.json",
                render_audio / f"{stem}{suffix}",
                _fingerprint(
                    cast, engines, chapter, emotion=emotion, narration=narration, codec=codec
                ),
                evidence=probes[index],
            )
        if hit is not None:
            metadata = _read_json(render_text / f"{stem}.json")
            issues[index] = metadata.get("speech_issues", [])
            playback.mark(index, "ready", metadata["audio_sha256"])
            event("validated", chapter=index, reused=True, audio_ms=hit.duration_ms)
        return hit

    def _render_chapter(chapter: ChapterFile, hit: ChapterFile | None = None) -> ChapterOutcome:
        """Render one chapter (one unit of work) without touching run state.

        Returns an outcome for :func:`_fold` to apply. A cooperative stop
        cleans this chapter's partial files and raises
        :class:`BuildStoppedError`; a chapter-level error comes back as
        ``error`` (non-strict) or raises :class:`BuildError` (strict).
        """
        index = chapter.chapter
        event("started", chapter=index)
        if stopped_fn():
            log_lines.append(
                f"build stopped: cooperative stop before chapter {index} (no bundle written)"
            )
            _log_now()
            raise BuildStoppedError(
                f"build: stopped: cooperative stop before chapter {index} "
                "(no bundle written; resume re-renders uncached)"
            )
        stem = f"ch{index:0{width}d}"
        audio_path = render_audio / f"{stem}{suffix}"
        json_path = render_text / f"{stem}.json"
        plan = resolve_chapter(
            cast,
            chapter,
            narrator_voice=voice,
            narrator_speed=speed,
            narrator_engine=narrator_engine,
            emotion=emotion,
        )
        fingerprint = _fingerprint(
            cast, engines, chapter, emotion=emotion, narration=narration, codec=codec
        )
        # Rust already checked and reported reusable chapters before synthesis.
        if orchestration != "rust":
            hit = _up_to_date(chapter)
        if hit is not None:
            return ChapterOutcome(
                index=index,
                title=chapter.title,
                hit=True,
                timed=hit,
                plan=plan,
                audio_path=audio_path,
                audio_ms=hit.duration_ms,
            )
        playback.mark(index, "rendering")
        chapter_stats = CacheStats()
        chapter_wall = time.monotonic()
        omitted_sids: list[int] = []
        assembled = None
        encode_future = None
        try:
            # Sentence-level stop + progress: wrap synth to emit per
            # sentence so the Rich bar and the JSONL tail see the same
            # cumulative numbers (previous chapters + this chapter so far).
            base_synth = _synth_fn(plan, chapter_stats, index)

            def _emit_synth(sentence: Sentence) -> np.ndarray:
                hits0, misses0 = chapter_stats.hits, chapter_stats.misses
                resolved = plan[sentence.sid]
                spoken = _spoken(sentence)
                request = _request(index, spoken, resolved)
                retry = review.retry_dir(work_dir, request) if has_retries else None
                if retry is not None and not retry.is_dir():
                    retry = None
                try:
                    with span("sentence", chapter=index):
                        audio = base_synth(spoken, retry)
                    if np.asarray(audio).size == 0:
                        raise ValueError(f"sentence {sentence.sid} synthesized to empty audio")
                except (BuildStoppedError, BuildError):
                    raise
                except Exception as exc:
                    audio = np.zeros(
                        assemble_mod.samples_for_ms(assemble_mod.PAUSE_SENTENCE_MS),
                        dtype=np.float32,
                    )
                    issues[index].append(
                        review.record(
                            work_dir,
                            index,
                            sentence,
                            request,
                            audio,
                            ["synthesis_failed"],
                            failure=True,
                            retried=retry is not None,
                        )
                    )
                    if strict:
                        raise
                    omitted_sids.append(sentence.sid)
                    log_lines.append(
                        f"chapter {index} {chapter.title}: sentence "
                        f"{sentence.sid} skipped ({type(exc).__name__}: {exc})"
                    )
                else:
                    with span("speech_check", chapter=index):
                        reasons = inspect_speech(audio, spoken.text, resolved.speed)
                    if reasons:
                        issues[index].append(
                            review.record(
                                work_dir,
                                index,
                                sentence,
                                request,
                                audio,
                                reasons,
                                failure=False,
                                retried=retry is not None,
                            )
                        )
                _emit_sentence(index, sentence, chapter_stats, hits0, misses0)
                return audio

            def check_stop() -> None:
                if stopped_fn():
                    raise BuildStoppedError(f"build: stopped while encoding chapter {index}")

            with span("assembly", chapter=index):
                with stage_times.timed("assemble"):
                    assembled = assemble_chapter(
                        chapter,
                        _emit_synth,
                        profile=narration.profile,
                        voice_of=lambda sentence: plan[sentence.sid].voice,
                        gain_of=lambda sentence: plan[sentence.sid].gain,
                        check_stop=check_stop,
                    )
            timed_chapter = _with_timings(chapter, assembled.timings, assembled.duration_ms)
            validation = ValidationResult()
            validate_sentence_timings(
                stem, timed_chapter, timed_chapter.sentences_in_order(), validation
            )
            if not validation.ok:
                raise BuildError("; ".join(validation.errors))

            def _do_encode() -> None:
                staged_audio = audio_path.with_suffix(f".pending{suffix}")
                staged_text = json_path.with_suffix(".pending.json")
                try:
                    with stage_times.timed("encode"), span("encode", chapter=index):
                        encode_assembled_chapter(
                            assembled,
                            staged_audio,
                            chapter_label=stem,
                            probe_fn=probes[index].measure,
                        )
                    payload = timed_chapter.to_dict()
                    payload[RENDER_FINGERPRINT_KEY] = fingerprint
                    payload["speech_issues"] = issues[index]
                    payload["fallback_silence_ms"] = {
                        str(sid): assemble_mod.PAUSE_SENTENCE_MS for sid in omitted_sids
                    }
                    payload["audio_sha256"] = probes[index].digest
                    _write_json(staged_text, payload)
                    with span("validation", chapter=index):
                        verified = chapter_up_to_date(
                            chapter,
                            staged_text,
                            staged_audio,
                            fingerprint,
                            expected_silence=payload["fallback_silence_ms"],
                            evidence=probes[index],
                        )
                    if verified is None:
                        raise BuildError(f"chapter {index} failed validation after encode")
                    if stopped_fn():
                        raise BuildStoppedError(f"build: stopped before publishing chapter {index}")
                    staged_audio.replace(audio_path)
                    staged_text.replace(json_path)
                    if omitted_sids:
                        playback.mark(index, "failed")
                    else:
                        playback.mark(index, "ready", payload["audio_sha256"])
                        event(
                            "validated", chapter=index, reused=False, audio_ms=verified.duration_ms
                        )
                finally:
                    staged_audio.unlink(missing_ok=True)
                    staged_text.unlink(missing_ok=True)

            while not encode_slots.acquire(timeout=0.1):
                if stopped_fn():
                    raise BuildStoppedError(f"build: stopped waiting to encode chapter {index}")
            try:
                encode_future = encode_pool.submit(_do_encode)
            except BaseException:
                encode_slots.release()
                raise
            encode_future.add_done_callback(lambda _: assembled.close())
            encode_future.add_done_callback(lambda _: encode_slots.release())
            chapter_wall_s = time.monotonic() - chapter_wall
        except BuildStoppedError:
            log_lines.append(f"chapter {index} {chapter.title}: stopped (partial cleaned)")
            _log_now()
            raise
        except Exception as exc:  # chapter-level: strict aborts, else record
            if stopped_fn():
                log_lines.append(f"chapter {index} {chapter.title}: stopped (partial cleaned)")
                _log_now()
                raise BuildStoppedError(
                    f"build: stopped: cooperative stop at chapter {index} "
                    "(partial chapter cleaned; resume re-renders)"
                ) from exc
            playback.mark(index, "failed")
            reason = f"{type(exc).__name__}: {exc}"
            if strict:
                log_lines.append(f"chapter {index} {chapter.title}: FAILED {reason}")
                log_lines.append(f"build aborted (strict): chapter {index} failed")
                _log_now()
                raise BuildError(f"chapter {index} failed: {exc}") from exc
            return ChapterOutcome(index=index, title=chapter.title, error=reason)
        finally:
            if assembled is not None and encode_future is None:
                assembled.close()
        return ChapterOutcome(
            index=index,
            title=chapter.title,
            timed=timed_chapter,
            plan=plan,
            audio_path=audio_path,
            audio_ms=assembled.duration_ms,
            stats=chapter_stats,
            sentences=len(timed_chapter.sentences_in_order()),
            omitted_sids=omitted_sids,
            wall_s=chapter_wall_s,
            encode_future=encode_future,
        )

    def _fold(outcome: ChapterOutcome) -> None:
        """Apply a finished chapter to the run state (parent thread only)."""
        nonlocal rendered, skipped, rendered_this_run, cache_hits, cache_misses
        index = outcome.index
        if outcome.error is not None:
            failed.append(index)
            failure_reasons[index] = outcome.error
            log_lines.append(f"chapter {index} {outcome.title}: FAILED {outcome.error}")
            return
        assert outcome.timed is not None
        assert outcome.plan is not None
        assert outcome.audio_path is not None
        timed[index] = outcome.timed
        audio_paths[index] = outcome.audio_path
        plans[index] = outcome.plan
        chapter_audio_ms[index] = outcome.audio_ms
        if outcome.hit:
            skipped += 1
            log_lines.append(f"chapter {index} {outcome.title}: skipped (up-to-date)")
            _emit_chapter("chapter_skipped", index, outcome.title, outcome.audio_ms)
            return
        assert outcome.stats is not None
        assert outcome.encode_future is not None
        rendered += 1
        rendered_this_run += 1
        cache_hits += outcome.stats.hits
        cache_misses += outcome.stats.misses
        stats_entries.append(
            {
                "audio_ms": outcome.audio_ms,
                "wall_s": round(outcome.wall_s, 3),
                "chapter": index,
                "sentences": outcome.sentences,
                "workers": workers,
            }
        )
        skip_note = ""
        if outcome.omitted_sids:
            omitted_sentences[index] = outcome.omitted_sids
            skip_note = f", {len(outcome.omitted_sids)} skipped"
        log_lines.append(
            f"chapter {index} {outcome.title}: rendered "
            f"({outcome.audio_ms} ms, {outcome.sentences} sentences; "
            f"audio {outcome.stats.hits} cached, "
            f"{outcome.stats.misses} rendered{skip_note})"
        )
        _emit_chapter("chapter_done", index, outcome.title, outcome.audio_ms)

    def _check_hook() -> None:
        """Test-only kill simulation: abort once ``hook`` chapters rendered."""
        if hook is not None and rendered_this_run >= hook:
            log_lines.append(
                f"build aborted: simulated failure after {hook} "
                "chapter(s) (test hook; rerun resumes)"
            )
            _log_now()
            raise BuildError(
                f"simulated failure after {hook} chapter(s) (test hook; rerun resumes)"
            )

    remaining = {c.chapter: c for c in render_chapters}
    rendering: set[Future[ChapterOutcome]] = set()
    encoding: dict[Future[None], ChapterOutcome] = {}
    render_pool = ThreadPoolExecutor(max_workers=workers)

    def _assembled(outcome: ChapterOutcome) -> None:
        if outcome.encode_future is None:
            _fold(outcome)
        else:
            encoding[outcome.encode_future] = outcome

    def _drain(*, admit: bool = False, finish: bool = False) -> None:
        """Poll on Rust ticks, wait for room on admission, or finish all work."""
        while rendering or encoding:
            full = len(rendering) >= workers or len(rendering) + len(encoding) >= workers + encoders
            block = finish or (admit and (full or hook is not None))
            done, _ = wait(
                [*rendering, *encoding], timeout=0.1 if block else 0, return_when=FIRST_COMPLETED
            )
            if stopped_fn():
                raise BuildStoppedError("build: stopped waiting for chapter completion")
            if not done and not block:
                return
            for future in done:
                if future in rendering:
                    rendering.remove(future)
                    _assembled(future.result())
                    continue
                outcome = encoding.pop(future)
                try:
                    future.result()
                except BuildStoppedError:
                    raise
                except Exception as exc:
                    playback.mark(outcome.index, "failed")
                    if strict:
                        log_lines.append(f"chapter {outcome.index}: FAILED to encode: {exc}")
                        log_lines.append(f"build aborted (strict): chapter {outcome.index} failed")
                        _log_now()
                        raise BuildError(
                            f"chapter {outcome.index} failed to encode: {exc}"
                        ) from exc
                    outcome.error = f"failed to encode: {exc}"
                _fold(outcome)
                _check_hook()

    def _submit(index: int) -> None:
        _drain(admit=True)
        chapter = remaining.pop(index)
        event("queued", chapter=index)
        if workers == 1 and orchestration != "rust":
            _assembled(_render_chapter(chapter))
        else:
            rendering.add(render_pool.submit(_render_chapter, chapter))

    def _run_rust() -> int:
        from rust_engine import rendered_sentences, run_rust_build

        callback_failed = False

        def _guard(callback: Callable[..., None]) -> Callable[..., None]:
            def _invoke(*args: Any) -> None:
                nonlocal callback_failed
                try:
                    callback(*args)
                except Exception:
                    callback_failed = True
                    raise

            return _invoke

        def _rust_progress(message: dict[str, Any]) -> None:
            _drain()
            if progress_listener is not None:
                with emit_lock:
                    progress_listener(message)

        speech = SpeechPlan(cache_dir, narration=narration)
        dependents: dict[int, list[int]] = {}
        pending: dict[int, int] = {}

        deferred: list[int] = []

        def _admit(index: int) -> None:
            # A later batch can finish first. Keep the encoder free for the
            # requested chapter without blocking Rust's acknowledgement loop.
            if mode != "throughput" and order[0] in remaining and index != order[0]:
                deferred.append(index)
                return
            _submit(index)
            if mode != "throughput" and index == order[0]:
                _drain(finish=True)
                for waiting in deferred:
                    _submit(waiting)
                deferred.clear()

        def _ready(owner: int) -> None:
            for index in dependents.pop(owner):
                pending[index] -= 1
                if not pending[index]:
                    _admit(index)

        manifest_chapters = []
        for chapter in render_chapters:
            if stopped_fn():
                raise BuildStoppedError("build: stopped preparing Rust chapters")
            hit = _up_to_date(chapter)
            if hit is not None:
                event("queued", chapter=chapter.chapter)
                _fold(_render_chapter(remaining.pop(chapter.chapter), hit))
                continue
            plan = resolve_chapter(
                cast,
                chapter,
                narrator_voice=voice,
                narrator_speed=speed,
                narrator_engine=narrator_engine,
                emotion=emotion,
            )
            kokoro = {sid: v for sid, v in plan.items() if v.engine == NARRATOR_ENGINE}
            if has_retries:
                for sentence in chapter.sentences_in_order():
                    resolved = kokoro.get(sentence.sid)
                    if (
                        resolved
                        and review.retry_dir(
                            work_dir, _request(chapter.chapter, _spoken(sentence), resolved)
                        ).exists()
                    ):
                        del kokoro[sentence.sid]
            items, owners = speech.requests(chapter, kokoro, engines)
            if not owners:
                _admit(chapter.chapter)
                continue
            pending[chapter.chapter] = len(owners)
            for owner in owners:
                dependents.setdefault(owner, []).append(chapter.chapter)
            if items:
                manifest_chapters.append(
                    dict(index=chapter.chapter, title=chapter.title, sentences=items)
                )
        if not manifest_chapters:
            return 0
        playback.mark(manifest_chapters[0]["index"], "rendering")
        pipeline = os.environ.get("SCRIBE_PIPELINE") != "sequential"
        try:
            with span("rust"):
                run_rust_build(
                    book_id=script.book_id,
                    chapters=manifest_chapters,
                    models_dir=str(models_dir),
                    device=normalized_device,
                    work_dir=work_dir,
                    cache_dir=str(cache_dir),
                    workers=workers if rust_workers is None else rust_workers,
                    batch_size=32,
                    worker_threads=worker_threads,
                    progress_listener=_guard(_rust_progress),
                    chapter_ready=_guard(_ready) if pipeline else None,
                    on_idle=_guard(_drain) if pipeline else None,
                    stopped_fn=stopped_fn,
                )
        except BuildStoppedError:
            log_lines.append(
                "rust orchestration stopped (orchestrator terminated; sentence cache kept)"
            )
            _log_now()
            raise
        except Exception as exc:
            if callback_failed:
                raise
            if not engine_auto:
                log_lines.append(f"rust orchestration failed: {exc}")
                _log_now()
                raise BuildError(f"rust orchestration failed: {exc}") from exc
            # Auto chose rust for speed only: the python render below fills what is missing.
            line = f"rust engine failed: {exc}; continuing with the Python engine"
            with emit_lock:
                _emit({"event": "rust_fallback", "reason": f"Rust engine failed: {exc}"})
            log_lines.append(line)
            _log_now()
            print(line, file=sys.stderr)
            return 0
        return rendered_sentences(work_dir / "build_results.json")

    rust_rendered = 0
    try:
        if show_progress:
            rich_bar.__enter__()
        try:
            if orchestration == "rust":
                rust_rendered = _run_rust()
            for index in list(remaining):
                _submit(index)
                if mode != "throughput" and index == order[0]:
                    _drain(finish=True)
            _drain(finish=True)
        finally:
            render_pool.shutdown(wait=True, cancel_futures=True)
            if show_progress:
                rich_bar.__exit__(None, None, None)

        if failed:
            details = ", ".join(f"chapter {i}: {failure_reasons[i]}" for i in failed)
            log_lines.append(f"build failed: {len(failed)} chapter(s) failed: {details}")
            _log_now()
            raise BuildError(f"{len(failed)} chapter(s) failed, no bundle written: {details}")

    finally:
        encode_pool.shutdown(wait=True, cancel_futures=True)
        review.save(work_dir, issues)

    pending_review = review.findings(work_dir)
    if pending_review:
        failures = sum(row["failure"] for row in pending_review)
        message = (
            f"speech review: {failures} failures, {len(pending_review) - failures} warnings. "
            f"See {work_dir / 'speech-review.json'}"
        )
        log_lines.append(message)
        _log_now()
        if review_speech:
            raise SpeechReviewRequired(
                message + ". Review the flagged sentences before export.",
                source_book_id=script.book_id, bundle_id=bundle_id,
                selected=selected, pending=len(pending_review),
            )
        print(message, file=sys.stderr)

    if stopped_fn():
        raise BuildStoppedError("build: stopped before bundle export")

    ordered_audio = [audio_paths[i] for i in selected]
    ordered_plans = [plans[i] for i in selected]
    # MV8: bundle speakers are the RESOLVED character keys (reuse the exact
    # plans used for synthesis/leveling/fingerprint — never re-resolve),
    # and the manifest voices map ships exactly those characters.
    voices_map = build_voices_map(cast, ordered_plans)

    def _remap_for_bundle(
        timed_chapter: ChapterFile, plan: dict[int, ResolvedVoice]
    ) -> ChapterFile:
        """EPUB remap, or the PDF-safe variant when pages are present.

        Blocks-form PDF chapters share block/sid addressing, so the same
        sid-keyed plan applies; the PDF variant additionally requires
        1-based ``page`` on every sentence (provenance for the writer's
        ``pages`` marks). EPUB chapters (no ``page`` anywhere) use the
        original.
        """
        sentences = timed_chapter.sentences_in_order()
        if any(s.page is not None for s in sentences):
            return remap_pdf_chapter_speakers(timed_chapter, plan)
        return remap_chapter_speakers(timed_chapter, plan)

    # Range bundles renumber consecutively for the writer (1..K in
    # selection order); the writer attaches source_index + range id.
    # Full builds pass through numbered 1..N (writer keeps 1.1 + existing id).
    bundle_numbered: list[ChapterFile] = []
    if is_range:
        for pos, src in enumerate(selected, start=1):
            remapped = _remap_for_bundle(timed[src], plans[src])
            bundle_numbered.append(
                ChapterFile(
                    spec_version=remapped.spec_version,
                    chapter=pos,
                    title=remapped.title,
                    duration_ms=remapped.duration_ms,
                    blocks=remapped.blocks,
                    pages=remapped.pages,
                )
            )
    else:
        bundle_numbered = [_remap_for_bundle(timed[i], plans[i]) for i in selected]
    if out_dir is not None:
        bundle_dir = Path(out_dir)
    else:
        bundle_dir = Path(bundle_root) / bundle_id
    write_bundle(
        bundle_numbered,
        ordered_audio,
        source,
        bundle_dir,
        voices=voices_map,
        codec=codec,
        omit_source=omit_source,
        source_indices=selected if is_range else None,
        bundle_id=bundle_id,
        chapter_probes=[probes[index] for index in selected],
    )

    stale_bundle = remove_stale_chapter_files(bundle_dir / "audio", len(selected), suffix)
    stale_bundle += remove_stale_chapter_files(bundle_dir / "text", len(selected), ".json")

    # The render loop only saw the orchestrator's fills as cache hits: count them as rendered.
    cache_hits -= rust_rendered
    cache_misses += rust_rendered
    totals["cached"] -= rust_rendered
    totals["rendered"] += rust_rendered
    total_audio_ms = sum(chapter_audio_ms[i] for i in selected)
    total_sentences = sum(len(timed[i].sentences_in_order()) for i in selected)
    wall_seconds = time.monotonic() - wall_start
    audio_seconds = total_audio_ms / 1000.0
    rtf = audio_seconds / wall_seconds if wall_seconds > 0 else 0.0

    removed = [p.name for p in (*stale_render, *stale_bundle)]
    log_lines.append(f"orphans removed: {', '.join(removed) if removed else 'none'}")
    stage_times.add("total", wall_seconds)
    log_lines.append(
        "stage timings (s): " + ", ".join(f"{k}={v:.2f}" for k, v in stage_times.snapshot().items())
    )
    log_lines.append(
        f"build done: chapters={len(selected)} rendered={rendered} "
        f"skipped={skipped} failed=0 total_audio_ms={total_audio_ms} "
        f"cached={cache_hits} synthesized={cache_misses} "
        f"wall_seconds={wall_seconds:.1f} real-time factor (RTF): {rtf:.2f}x"
    )
    if page_resolution:
        log_lines.append(page_resolution)
    try:
        _log_now()
    except OSError as exc:
        raise BuildError(
            f"bundle written to {bundle_dir} but {LOG_FILENAME} unwritable: {exc}"
        ) from exc
    _record_build_stats(work_dir, stats_entries)
    _emit(
        make_event(
            "build_done",
            chapter=0,
            cached=totals["cached"],
            rendered=totals["rendered"],
            audio_ms=total_audio_ms,
            wall_s=wall_seconds,
        ) | {"bundle_id": bundle_id}
    )

    event(
        "counts",
        hits=cache_hits,
        misses=cache_misses,
        omitted=sum(len(sids) for sids in omitted_sentences.values()),
    )
    return BuildResult(
        book_id=bundle_id,
        title=script.title,
        work_dir=work_dir,
        bundle_dir=bundle_dir,
        log_path=work_dir / LOG_FILENAME,
        chapters_total=len(selected),
        rendered=rendered,
        skipped=skipped,
        failed=[],
        omitted_sentences=omitted_sentences,
        total_sentences=total_sentences,
        total_audio_ms=total_audio_ms,
        wall_seconds=wall_seconds,
        rtf=rtf,
        strict=strict,
        cache_hits=cache_hits,
        cache_misses=cache_misses,
        source_chapters_total=len(all_chapters),
        selected_chapters=list(selected),
        page_resolution=page_resolution,
        is_range=is_range,
    )
