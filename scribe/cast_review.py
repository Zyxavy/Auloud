# Auloud Scribe - turns ebooks into multi-voice audiobooks (PC tool).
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

"""Offline cast statistics, quote selection and impact."""

from pathlib import Path
from typing import Any
from collections.abc import Callable, Iterable
from draft_store import IndexedChapters, chapter_counts
from bundle.models import ChapterFile
from text.cast import ResolvedVoice
from text.dialogue_cast import iter_draft_quotes, context_quotes
from text.cast import (
    CHARACTERS_KEY,
    DEFAULT_FEMALE_VOICE,
    DEFAULT_MALE_VOICE,
    NARRATOR,
    PALETTE_NARRATOR_VOICE,
    DEFAULT_FEMALE_KEY,
    DEFAULT_MALE_KEY,
)
from text.dialogue_cast import DraftQuote

COMMENT_WARNING = (
    "cast.yaml has # comments, and saving from this view rewrites the file "
    "with PyYAML, which drops comments. Your voices, speeds, aliases and "
    "overrides are preserved, but comment lines will be lost. "
    "Keep hand notes in a separate file if they matter."
)

#: Raw speaker surfaces at or below this line count land in the "minor"
#: collapsible (bit parts that resolve to generics; informational only).
MINOR_LINES = 3


def narration_lines(script: dict[str, Any] | None) -> int:
    chapters = (script or {}).get("chapters")
    if isinstance(chapters, IndexedChapters):
        return sum(chapter_counts(chapters, i)[0] for i in range(len(chapters)))
    if not isinstance(chapters, list):
        return 0
    total = 0
    for chapter in chapters:
        if not isinstance(chapter, dict):
            continue
        for block in chapter.get("blocks") or []:
            if not isinstance(block, dict):
                continue
            for sentence in block.get("sentences") or []:
                if isinstance(sentence, dict) and sentence.get("kind") != "dialogue":
                    total += 1
    return total


def resolve_draft_chapter(
    cast: dict[str, Any],
    chapter: ChapterFile,
) -> dict[int, ResolvedVoice]:
    from build import narrator_entry_fallback, resolve_chapter

    voice, speed, engine = narrator_entry_fallback(cast)
    return resolve_chapter(
        cast,
        chapter,
        narrator_voice=voice,
        narrator_speed=speed,
        narrator_engine=engine,
    )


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
    load_engine: Callable[[str], Any] | None = None,
) -> dict[str, Any]:
    from build import CACHE_DIRNAME, SpeechPlan, _recent_rtf, narrator_entry_fallback
    from bundle.models import BundleError, ChapterFile
    from draft_store import IndexedChapters
    from text.dialogue_cast import chapter_quotes, draft_chapters, iter_draft_quotes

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
        if speech is not None and load_engine is not None:
            try:
                for name in {v.engine for v in after.values()} - engines.keys():
                    engines[name] = load_engine(name)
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


def quote_page(
    script,
    cast,
    book_id,
    confidence,
    page,
    per_page,
    speaker,
    search,
    *,
    eligible=False,
    with_context=False,
):
    search = search.strip().casefold()
    total = 0
    start = (page - 1) * per_page
    items: list[dict[str, Any]] = []
    entries = (
        context_quotes(script, cast, eligible, None)
        if eligible or with_context
        else ((q, None, None) for q in iter_draft_quotes(script))
    )
    for entry, context, _ in entries:
        if confidence == "low" and entry.sentences[0].confidence != "low":
            continue
        if search and search not in entry.payload()["text"].casefold():
            continue
        if speaker and (
            cast is None or not any(v.character == speaker for v in entry.voices(cast))
        ):
            continue
        total += 1
        if not start < total <= start + per_page:
            continue
        roles = (
            list(dict.fromkeys(voice.character for voice in entry.voices(cast)))
            if cast is not None
            else []
        )
        item = {**entry.payload(), "rule": "", "resolved": roles[0] if roles else None}
        item["overridden"] = cast is not None and entry.overridden(cast)
        if len(roles) > 1:
            item["resolved_roles"] = roles
        if with_context:
            item["context"] = context
        items.append(item)
    return dict(
        book_id=book_id,
        total=total,
        page=page,
        per_page=per_page,
        confidence=confidence,
        quotes=items,
    )
