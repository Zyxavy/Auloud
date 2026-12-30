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

"""Slice 6 UI6: Cast patch operations and read models (pure where possible).

``cast.yaml`` stays the source of truth. The UI never writes raw YAML: every
edit is a typed patch op applied to the freshly-read file through the MV5
:mod:`text.cast` functions, then validated with :func:`text.cast
.validate_cast` before anything hits disk. Full replaces (``PUT``) validate
the same way. Writes are guarded by the file's mtime: a hand edit made
meanwhile is a ``409`` conflict carrying the current state, never a silent
overwrite.

Supported ops (``PATCH`` ``ops`` list, applied in order, atomically — every
op validates before any write, so a bad op aborts the whole list)::

    {"op": "set_voice", "character": "Alice", "voice": "jf_alpha"}
    {"op": "set_voice", "character": "Bob", "voice": "en_US-lessac-low", "engine": "piper"}
    {"op": "set_speed", "character": "Alice", "speed": 1.1}
    {"op": "set_first_person", "value": "narrator"}   # or a character/alias
    {"op": "add_override", "chapter": 1, "block": 8, "quote": 1, "speaker": "Bob"}
    {"op": "add_override", "match": "^\\"Run!\\"", "speaker": "Alice"}
    {"op": "remove_override", "index": 0}             # or a quote key / match

Patch errors are shaped ``{file, rule, message}``. Errors that come out of
:func:`text.cast.validate_cast` are re-split verbatim (rejoining
``file + ": " + rule + ": " + message`` gives the CLI string exactly); op
structural errors use rule ``bad-op`` / ``override-not-found``.

YAML-comments verdict (plan D6, loud by design): the writer is PyYAML
(``yaml.safe_dump``), which cannot round-trip ``#`` comments — and adding a
round-trip library (ruamel.yaml) would be a new dependency, which needs
asking first. So a UI save preserves every hand-edited *value* (the patch
applies onto the freshly-read file) but drops ``#`` comments. This is
documented here, in the ``GET`` response (``has_comments`` plus
:const:`COMMENT_WARNING`, so the Cast view can banner it only when the file
actually has comments), and in ``docs/DECISIONS.md``. The mtime guard is what
protects hand edits from silent destruction, not comment preservation.

UI7 versioned audition cache (added, flat UI6 lookup kept for seeding):
clips are keyed by ``(voice, engine version, sample text)`` under
``<workspace>/.scribe/voice-samples/<safe-version>/<text-hash>/`` (see
:func:`versioned_samples_dir`). The engine version comes from package
metadata only (never a model load), the text hash from the fixed audition
sentence, and the ``GET`` path serves versioned first with a legacy flat
fallback. Generation runs as a detached ``voices-sample`` job (never inside
the server process); concurrent requests for the same missing clip coalesce
to one job (see the UI7 D-entry).
"""

from __future__ import annotations

import re
from collections.abc import Iterable
from pathlib import Path
from typing import Any

from cast_edit import (
    CastPatchError as CastPatchError,
    CastConflictError as CastConflictError,
    split_shaped as split_shaped,
    shaped_validation_errors as shaped_validation_errors,
    detect_comments as detect_comments,
    read_cast_state as read_cast_state,
    apply_ops as apply_ops,
    validate_ops_atomic as validate_ops_atomic,
    mutate_cast as mutate_cast,
)
from text.cast import (
    CHARACTERS_KEY,
    DEFAULT_FEMALE_VOICE,
    DEFAULT_MALE_VOICE,
    NARRATOR,
    PALETTE_NARRATOR_VOICE,
    CHARACTER_PALETTE,
    DEFAULT_FEMALE_KEY,
    DEFAULT_MALE_KEY,
)
from text.dialogue_cast import DraftQuote

#: ``cast.yaml`` filename inside each ``.scribe/<book-id>/`` work dir.
CAST_FILENAME = "cast.yaml"
#: ``cast_report.md`` filename beside it (MV6 draft output, read-only here).
CAST_REPORT_FILENAME = "cast_report.md"
#: ``script.json`` filename beside it (MV6 draft output; quote picker source).
SCRIPT_FILENAME = "script.json"
#: Workspace-relative audition-clip cache (flat in UI6; UI7 versions it —
#: see :func:`find_sample_file` and the D-entry).
SAMPLES_DIRNAME = "voice-samples"

#: Shown (by the Cast view, only when ``has_comments``) because a UI save
#: rewrites ``cast.yaml`` with PyYAML and drops ``#`` comments (see module
#: docstring). Values are always preserved; comments are not.
COMMENT_WARNING = (
    "cast.yaml has # comments, and saving from this view rewrites the file "
    "with PyYAML, which drops comments. Your voices, speeds, aliases and "
    "overrides are preserved, but comment lines will be lost. "
    "Keep hand notes in a separate file if they matter."
)

#: Raw speaker surfaces at or below this line count land in the "minor"
#: collapsible (bit parts that resolve to generics; informational only).
MINOR_LINES = 3

#: Quote picker page size default / hard cap (full novels have thousands).
QUOTES_DEFAULT_PER_PAGE = 100
QUOTES_MAX_PER_PAGE = 500

#: Voice dropdown source for UI6: the D-036 palette only (the voices draft
#: ever assigns, plus the legacy Slice 2 narrator). No model is loaded, so
#: this stays fast and offline; :func:`available_voices` extends it to the
#: full engine list whenever a models dir holds the archive.
PALETTE_VOICES: tuple[str, ...] = tuple(
    sorted(
        {
            PALETTE_NARRATOR_VOICE,
            "af_heart",  # legacy Slice 2 narrator default (SW5 casts)
            DEFAULT_FEMALE_VOICE,
            DEFAULT_MALE_VOICE,
            *CHARACTER_PALETTE,
        }
    )
)

#: Audition-clip voice names are strict (same guard style as book/job ids).
_VOICE_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]*")


def check_voice_name(voice: str) -> str:
    """Validate an audition voice id (strict shape, traversal-proof)."""
    text = str(voice or "")
    if _VOICE_RE.fullmatch(text) is None:
        raise ValueError(f"{text}: path-traversal: bad voice id")
    return text


def samples_dir(workspace: Path | str) -> Path:
    """``<workspace>/.scribe/voice-samples`` (UI6 flat clip cache)."""
    return Path(workspace) / ".scribe" / SAMPLES_DIRNAME


def find_sample_file(directory: Path | str, voice: str) -> Path | None:
    """Locate a cached audition clip for ``voice`` (None when absent).

    Exact ``<voice>.wav`` wins; otherwise the first ``*-<voice>.wav`` (the
    ``scribe voices --sample`` zero-padded ``NN-<voice>.wav`` shape), so the
    workspace cache can be seeded by pointing ``--out-dir`` at it or by
    copying files in. UI7 keeps this lookup for the legacy flat cache and
    adds a versioned lookup (see :func:`find_versioned_sample`); the ``GET``
    path serves versioned first with this flat shape as the fallback.
    """
    name = check_voice_name(voice)
    folder = Path(directory)
    exact = folder / f"{name}.wav"
    if exact.is_file():
        return exact
    candidates = sorted(folder.glob(f"*-{name}.wav"))
    for candidate in candidates:
        if candidate.is_file():
            return candidate
    return None


# --- UI7 versioned audition cache -------------------------------------------
# Keyed by (voice, engine version, sample text) so an engine upgrade
# regenerates exactly once. The server never loads the TTS model: the
# version comes from package metadata, the text hash from the fixed
# audition sentence, and synthesis runs in a detached job.


def sample_text() -> str:
    """Fixed audition sentence (no model load; mirrors ``tts.voices``)."""
    from tts.voices import SAMPLE_TEXT as _TEXT

    return str(_TEXT)


def sample_text_hash(text: str | None = None) -> str:
    """12-hex sha256 of the audition sentence (cache-key segment)."""
    import hashlib

    content = text if text is not None else sample_text()
    return hashlib.sha256(str(content).encode("utf-8")).hexdigest()[:12]


def get_engine_version() -> str:
    """Engine version identity without loading the model (package metadata).

    Matches :attr:`tts.kokoro.KokoroEngine.engine_version`
    (``kokoro-onnx <pkg>``) without importing the engine, onnxruntime, or
    any model file, so the server process stays model-free. Tests inject a
    fake version through the app seam instead of patching this.
    """
    import importlib.metadata

    try:
        pkg = importlib.metadata.version("kokoro-onnx")
    except Exception:
        pkg = "unknown"
    return f"kokoro-onnx {pkg}"


def piper_engine_version() -> str:
    """Piper version identity without loading a model (SW3, same contract).

    Matches :attr:`tts.piper.PiperEngine.engine_version`
    (``piper-tts <pkg>``); package metadata only, never a model load.
    """
    import importlib.metadata

    try:
        pkg = importlib.metadata.version("piper-tts")
    except Exception:
        pkg = "unknown"
    return f"piper-tts {pkg}"


def engine_version_for(engine: str) -> str:
    """Version identity for a supported engine id (SW3)."""
    if engine == "piper":
        return piper_engine_version()
    return get_engine_version()


def sanitize_engine_version(version: str) -> str:
    """Filesystem-safe version segment ( traversal-proof, never empty)."""
    text = re.sub(r"[^A-Za-z0-9]+", "-", str(version or "").strip())
    text = text.strip("-")
    return text or "unknown-version"


def versioned_samples_dir(
    workspace: Path | str,
    engine_version: str | None = None,
    text_hash: str | None = None,
) -> Path:
    """``<workspace>/.scribe/voice-samples/<safe-version>/<text-hash>/``."""
    version = sanitize_engine_version(
        engine_version if engine_version is not None else get_engine_version()
    )
    thash = str(text_hash or sample_text_hash())
    if re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]*", thash) is None:
        raise ValueError(f"{thash}: path-traversal: bad sample text hash")
    return samples_dir(workspace) / version / thash


def find_versioned_sample(
    workspace: Path | str,
    voice: str,
    engine_version: str | None = None,
    text_hash: str | None = None,
) -> Path | None:
    """Versioned clip lookup (exact then ``*-<voice>.wav``; None absent)."""
    name = check_voice_name(voice)
    folder = versioned_samples_dir(workspace, engine_version, text_hash)
    exact = folder / f"{name}.wav"
    if exact.is_file():
        return exact
    for candidate in sorted(folder.glob(f"*-{name}.wav")):
        if candidate.is_file():
            return candidate
    return None


def find_cached_clip(
    workspace: Path | str,
    voice: str,
    engine_version: str | None = None,
    text_hash: str | None = None,
) -> tuple[Path | None, bool]:
    """``(path, is_versioned)``: versioned hit wins, else the legacy flat.

    Returns ``(None, False)`` when absent. The flag drives caching headers
    (versioned clips are immutable; legacy flat clips are not).
    """
    hit = find_versioned_sample(workspace, voice, engine_version, text_hash)
    if hit is not None:
        return hit, True
    legacy = find_sample_file(samples_dir(workspace), voice)
    if legacy is not None:
        return legacy, False
    return None, False


#: Kokoro voice-prefix locales (first id letter; heuristic, display only).
_VOICE_LOCALES = {
    "a": "American",
    "b": "British",
    "e": "Spanish",
    "h": "Hindi",
    "i": "Italian",
    "j": "Japanese",
    "p": "Portuguese",
    "z": "Chinese",
}

#: Kokoro voice-prefix genders (second id letter; heuristic, display only).
_VOICE_GENDERS = {"f": "female", "m": "male"}


def describe_voice(voice: str) -> dict[str, str]:
    """``{name, locale, gender}`` from the voice id (display only).

    Kokoro ids read from the two-letter prefix: ``af_bella`` American
    female, ``bm_lewis`` British male, ``jf_alpha`` Japanese female,
    ``zf_xiaoxiao`` Chinese female, ``im_nicola`` Italian male. Piper
    model stems carry ``language_REGION`` instead (``en_US-ryan-low``):
    those report the raw ``en-US`` tag with gender ``unknown`` (voices
    ship no gender metadata). Unknown prefixes stay ``unknown`` rather
    than failing; the audition never depends on these hints.
    """
    import re as _re

    name = str(voice or "")
    piper = _re.match(r"^([A-Za-z]{2})_([A-Za-z]{2})-", name)
    if piper is not None:
        return {"name": name, "locale": f"{piper.group(1)}-{piper.group(2)}", "gender": "unknown"}
    prefix = name.split("_", 1)[0].lower() if "_" in name else name[:2].lower()
    locale = _VOICE_LOCALES.get(prefix[:1], "unknown") if prefix else "unknown"
    gender = _VOICE_GENDERS.get(prefix[1:2], "unknown") if len(prefix) >= 2 else "unknown"
    return {"name": name, "locale": locale, "gender": gender}


def palette_details() -> list[dict[str, str]]:
    """One :func:`describe_voice` entry per :data:`PALETTE_VOICES` (sorted)."""
    return [describe_voice(voice) for voice in PALETTE_VOICES]


def resolve_models_dir(workspace: Path | str) -> Path:
    """``<workspace>/models`` when present, else the CWD ``models``.

    Same rule the plan/preflight path uses (see the ``models_dir`` lines in
    ``ui/app.py``): the workspace wins so accept workspaces are hermetic,
    the CLI default covers running from ``scribe/``.
    """
    candidate = Path(workspace) / "models"
    return candidate if candidate.is_dir() else Path("models")


def available_voices(workspace: Path | str, engine: str = "kokoro") -> tuple[list[str], str]:
    """Voice ids for dropdowns and grids plus where they came from.

    The full engine list (Kokoro archive keys or Piper model stems, no
    model load — see :func:`tts.voices.engine_voice_names`) when a models
    dir holds the source, else the D-036 :data:`PALETTE_VOICES` fallback
    (Kokoro engine only; Piper has no palette). Returns ``(voices,
    source)`` with source ``"engine"`` or ``"palette"``.
    """
    names = None
    try:
        from tts.voices import engine_voice_names

        names = engine_voice_names(resolve_models_dir(workspace), engine=engine)
    except Exception:
        names = None
    if names:
        return names, "engine"
    if engine == "kokoro":
        return list(PALETTE_VOICES), "palette"
    return [], "engine"


def available_voice_details(
    workspace: Path | str, engine: str = "kokoro"
) -> tuple[list[dict[str, str]], str]:
    """One :func:`describe_voice` entry per available voice, plus source."""
    voices, source = available_voices(workspace, engine=engine)
    return [describe_voice(voice) for voice in voices], source


# --- patch ops (pure: dict in, new dict out, never mutating the input) -------


def _voice_speed_for(cast: dict[str, Any], character: str) -> tuple[str, float]:
    if character == NARRATOR:
        entry = cast.get(NARRATOR)
        fallback = PALETTE_NARRATOR_VOICE
    elif character == DEFAULT_FEMALE_KEY:
        entry = cast.get(DEFAULT_FEMALE_KEY)
        fallback = DEFAULT_FEMALE_VOICE
    elif character == DEFAULT_MALE_KEY:
        entry = cast.get(DEFAULT_MALE_KEY)
        fallback = DEFAULT_MALE_VOICE
    else:
        characters = cast.get(CHARACTERS_KEY)
        entry = characters.get(character) if isinstance(characters, dict) else None
        fallback = DEFAULT_FEMALE_VOICE
    voice = fallback
    speed = 1.0
    if isinstance(entry, dict):
        raw_voice = entry.get("voice")
        if isinstance(raw_voice, str) and raw_voice.strip():
            voice = raw_voice
        elif isinstance(raw_voice, list) and any(
            isinstance(v, str) and v.strip() for v in raw_voice
        ):
            # A multi-voice pool picks one voice per quote at resolution time;
            # the per-character row shows the first member as a label.
            pool = [v for v in raw_voice if isinstance(v, str) and v.strip()]
            voice = pool[0]
        raw_speed = entry.get("speed", 1.0)
        if isinstance(raw_speed, (int, float)) and not isinstance(raw_speed, bool):
            speed = float(raw_speed)
    return voice, speed


def build_cast_stats(
    cast: dict[str, Any],
    quotes: Iterable[DraftQuote],
    narration_lines: int,
    speaker_ms: dict[str, int] | None = None,
) -> tuple[list[dict[str, Any]], list[dict[str, Any]], int, int]:
    """Per-character table rows plus the minor-voices collapsible.

    Rows cover the narrator, every ``characters`` entry and both generics
    (voice/speed from the cast, lines from quote resolution over the draft,
    minutes from bundle timings when given, low-confidence counts from the
    draft). The minor list holds raw surfaces at or below :const:`MINOR_LINES`
    lines (bit parts resolving to generics; informational — promoting one
    means adding a ``characters`` entry by hand).
    """
    speaker_ms = speaker_ms or {}
    examples: dict[str, tuple[tuple[int, int, int], str]] = {}
    by_surface: dict[str, int] = {}
    lines: dict[str, int] = {}
    low: dict[str, int] = {}
    for entry in quotes:
        character = entry.voices(cast)[0].character
        surface = entry.sentences[0].speaker or "unknown"
        examples.setdefault(surface, (entry.key, character))
        by_surface[surface] = by_surface.get(surface, 0) + 1
        lines[character] = lines.get(character, 0) + 1
        if entry.sentences[0].confidence == "low":
            low[character] = low.get(character, 0) + 1

    characters = cast.get(CHARACTERS_KEY)
    characters = characters if isinstance(characters, dict) else {}
    ordered = (
        [NARRATOR]
        + sorted(k for k in characters if isinstance(k, str))
        + [DEFAULT_FEMALE_KEY, DEFAULT_MALE_KEY]
    )
    rows: list[dict[str, Any]] = []
    for character in ordered:
        voice, speed = _voice_speed_for(cast, character)
        count = narration_lines if character == NARRATOR else lines.get(character, 0)
        ms = int(speaker_ms.get(character, 0))
        row: dict[str, Any] = {
            "character": character,
            "kind": (
                "narrator"
                if character == NARRATOR
                else (
                    "generic"
                    if character in (DEFAULT_FEMALE_KEY, DEFAULT_MALE_KEY)
                    else "character"
                )
            ),
            "voice": voice,
            "speed": speed,
            "lines": count,
            "minutes": round(ms / 60000.0, 1),
            "low": 0 if character == NARRATOR else low.get(character, 0),
        }
        entry = cast.get(character)
        if (
            character in (DEFAULT_FEMALE_KEY, DEFAULT_MALE_KEY)
            and isinstance(entry, dict)
            and isinstance(entry.get("voice"), list)
        ):
            row["pool"] = [v for v in entry["voice"] if isinstance(v, str) and v.strip()]
        rows.append(row)

    minor: list[dict[str, Any]] = []
    for surface in sorted(by_surface, key=lambda s: (by_surface[s], s.lower())):
        count = by_surface[surface]
        if count > MINOR_LINES:
            continue
        (chapter, block, quote), resolved = examples[surface]
        minor.append(
            {
                "speaker": surface,
                "lines": count,
                "resolved": resolved,
                "example": {
                    "chapter": chapter,
                    "block": block,
                    "quote": quote,
                },
            }
        )
    return rows, minor, sum(lines.values()), sum(low.values())


def cast_impact(
    old_cast: dict[str, Any],
    new_cast: dict[str, Any],
    script: dict[str, Any] | None,
    *,
    work_dir: Path | None = None,
    models: Path | None = None,
) -> dict[str, Any]:
    from build import CACHE_DIRNAME, SpeechPlan, _recent_rtf, narrator_entry_fallback
    from bundle.models import BundleError, ChapterFile
    from draft_store import IndexedChapters
    from text.dialogue_cast import chapter_quotes, draft_chapters, iter_draft_quotes

    from .scene import load_preview_engine, resolve_draft_chapter

    chapters: set[int] = set()
    sentences = 0
    from audio.narration import Narration

    speech = (
        SpeechPlan(work_dir / CACHE_DIRNAME, narration=Narration.load(work_dir))
        if work_dir
        else None
    )
    engines = {}
    indexed = isinstance((script or {}).get("chapters"), IndexedChapters)
    narrator_same = narrator_entry_fallback(old_cast) == narrator_entry_fallback(new_cast)
    changed_quotes = 0
    for raw in draft_chapters(script, dialogue_only=narrator_same):
        if indexed:
            changed_quotes += sum(
                q.voices(old_cast) != q.voices(new_cast) for q in chapter_quotes([raw])
            )
        try:
            chapter = ChapterFile.from_dict(raw)
        except BundleError:
            continue
        before = resolve_draft_chapter(old_cast, chapter)
        after = resolve_draft_chapter(new_cast, chapter)
        if before == after:
            continue
        chapters.add(chapter.chapter)
        sentences += sum(before.get(sid) != voice for sid, voice in after.items())
        if speech is not None and models is not None:
            try:
                for name in {v.engine for v in after.values()} - engines.keys():
                    engines[name] = load_preview_engine(name, models)
            except (ImportError, OSError, ValueError):
                speech = None
                continue
            speech.requests(chapter, after, engines)

    if not indexed:
        changed_quotes = sum(
            q.voices(old_cast) != q.voices(new_cast) for q in iter_draft_quotes(script)
        )
    result = {
        "quotes": changed_quotes,
        "chapters": sorted(chapters),
    }
    if work_dir is not None:
        rtf = _recent_rtf(work_dir)
        result.update(
            sentences=sentences,
            requests=sum(owner is not None for owner in speech.owners.values()) if speech else None,
            estimated_seconds=speech.characters / 15 / rtf if speech and rtf else None,
        )
    return result
