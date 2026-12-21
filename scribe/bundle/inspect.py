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

"""``scribe inspect`` reader (SW9): chapters, speakers, sample sentences.

Reads a bundle with the SW2 models (:class:`bundle.models.Manifest`,
:class:`bundle.models.ChapterFile`) and renders a short human summary:
one line per chapter (index/title/duration), declared speakers with
sentence counts, and the first 1-2 sentences of each chapter as samples.

This is a READER, not a validator: it deliberately does not run
:func:`bundle.validate.validate_bundle`, whose ffprobe audio probe would
reject bundles with placeholder or missing MP3s (like the shared
``spec/fixtures``). Structural problems (missing/invalid manifest or
chapter JSON, index mismatches) raise :class:`InspectError` with every
problem named, so the thin CLI prints them cleanly instead of a
traceback. No network access; no audio decoding.
"""

from __future__ import annotations

import json
from dataclasses import dataclass, field
from pathlib import Path

from bundle.models import BundleError, ChapterFile, Manifest
from draft import format_duration

#: How many opening sentences per chapter are shown as samples.
SAMPLE_SENTENCES = 2


class InspectError(ValueError):
    """A bundle cannot be inspected (missing/invalid manifest or chapters)."""


@dataclass
class ChapterSummary:
    """One chapter's inspect line: duration plus up to two sample texts."""

    index: int
    title: str
    duration_ms: int
    sentence_count: int
    samples: list[str] = field(default_factory=list)
    pages: list[tuple[int, int]] = field(default_factory=list)
    #: Manifest ``audio`` path of this chapter (None for unrendered chapters).
    audio: str | None = None


@dataclass
class InspectResult:
    """Outcome of :func:`inspect_bundle` (everything :func:`format_inspect`
    prints). ``speakers`` maps each declared voice to its sentence count,
    in manifest order, with any undeclared speakers appended. ``speaker_ms``
    maps each speaker to its spoken milliseconds (sum of ``end_ms`` minus
    ``start_ms`` across its sentences, MV8); ``speaker_low`` maps each
    speaker to its low-confidence sentence count (from the ``confidence``
    field when present — bundle JSON omits it by spec, so real bundles
    report zero and tests supply it explicitly)."""

    bundle_dir: Path
    book_id: str
    title: str
    author: str | None
    total_duration_ms: int
    #: Manifest ``render_state`` (None for 1.x books).
    render_state: str | None = None
    #: Manifest ``audio.format`` (None for unrendered ``none`` books).
    audio_format: str | None = None
    chapters: list[ChapterSummary] = field(default_factory=list)
    speakers: dict[str, int] = field(default_factory=dict)
    speaker_ms: dict[str, int] = field(default_factory=dict)
    speaker_low: dict[str, int] = field(default_factory=dict)


def _read_json(path: Path, label: str, errors: list[str]) -> object | None:
    """Parse ``path`` as UTF-8 JSON; on any problem record ``label`` + reason."""
    try:
        raw = path.read_bytes()
    except OSError as exc:
        errors.append(f"{label}: cannot read file: {exc.strerror or exc}")
        return None
    try:
        return json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError) as exc:
        errors.append(f"{label}: invalid JSON: {exc}")
        return None


def inspect_bundle(bundle_dir: Path | str) -> InspectResult:
    """Read ``bundle_dir`` and summarize it; raise :class:`InspectError`.

    Every problem names the file and the rule broken (mirroring the SW2
    validator's style), collected across the manifest and all chapters so
    one broken chapter file does not hide the next.
    """
    root = Path(bundle_dir)
    errors: list[str] = []
    manifest_path = root / "manifest.json"
    if not manifest_path.is_file():
        raise InspectError(f"manifest.json: file missing in {root}")
    data = _read_json(manifest_path, "manifest.json", errors)
    manifest: Manifest | None = None
    if data is not None:
        try:
            manifest = Manifest.from_dict(data)
        except BundleError as exc:
            errors.append(f"manifest.json: {exc}")
    if manifest is None:
        raise InspectError("; ".join(errors) if errors else "manifest.json: unreadable")
    if not manifest.chapters:
        errors.append("manifest.json: no chapters listed")
        raise InspectError("; ".join(errors))

    speakers: dict[str, int] = {name: 0 for name in manifest.voices}
    speaker_ms: dict[str, int] = {name: 0 for name in manifest.voices}
    speaker_low: dict[str, int] = {name: 0 for name in manifest.voices}
    summaries: list[ChapterSummary] = []
    for entry in manifest.chapters:
        label = entry.text or f"chapter {entry.index}"
        chapter: ChapterFile | None = None
        text_path = root / entry.text if entry.text else None
        if text_path is None or not text_path.is_file():
            errors.append(f"manifest.json: chapter {entry.index} text file missing {label}")
        else:
            raw = _read_json(text_path, label, errors)
            if raw is not None:
                try:
                    chapter = ChapterFile.from_dict(raw)
                except BundleError as exc:
                    errors.append(f"{label}: {exc}")
        if chapter is not None and chapter.chapter != entry.index:
            errors.append(
                f"{label}: chapter is {chapter.chapter}, manifest lists index {entry.index}"
            )
            chapter = None
        sentences = chapter.sentences_in_order() if chapter is not None else []
        for sentence in sentences:
            speakers[sentence.speaker] = speakers.get(sentence.speaker, 0) + 1
            # Spec v2.0 (IN1): unrendered sentences carry no timings (None);
            # they contribute no spoken milliseconds instead of crashing.
            if sentence.start_ms is None or sentence.end_ms is None:
                spoken = 0
            else:
                spoken = sentence.end_ms - sentence.start_ms
            if spoken < 0:
                spoken = 0
            speaker_ms[sentence.speaker] = speaker_ms.get(sentence.speaker, 0) + spoken
            if sentence.confidence == "low":
                speaker_low[sentence.speaker] = speaker_low.get(sentence.speaker, 0) + 1
            else:
                speaker_low.setdefault(sentence.speaker, speaker_low.get(sentence.speaker, 0))
        title = chapter.title if chapter is not None else entry.title
        # Spec v2.0 (IN1): unrendered entries omit duration_ms (None);
        # inspect shows 0 ms instead of crashing (validation owns the rules).
        duration = entry.duration_ms if entry.duration_ms is not None else 0
        page_marks = (
            [(p.page, p.start_ms) for p in (chapter.pages or [])]
            if chapter is not None and chapter.pages is not None
            else []
        )
        summaries.append(
            ChapterSummary(
                index=entry.index,
                title=title,
                duration_ms=duration,
                sentence_count=len(sentences),
                samples=[s.text for s in sentences[:SAMPLE_SENTENCES]],
                pages=page_marks,
                audio=entry.audio,
            )
        )

    if errors:
        raise InspectError("; ".join(errors))
    for name in speakers:
        speaker_ms.setdefault(name, 0)
        speaker_low.setdefault(name, 0)
    return InspectResult(
        bundle_dir=root,
        book_id=manifest.id,
        title=manifest.title,
        author=manifest.author,
        total_duration_ms=sum(s.duration_ms for s in summaries),
        render_state=manifest.render_state,
        audio_format=manifest.audio.format if manifest.audio is not None else None,
        chapters=summaries,
        speakers=speakers,
        speaker_ms=speaker_ms,
        speaker_low=speaker_low,
    )


def format_inspect(result: InspectResult, *, speakers_detail: bool = False) -> str:
    """Render :class:`InspectResult` as human-readable lines.

    :param speakers_detail: MV8 ``--speakers`` view: per-speaker lines and
        spoken seconds (from timings) instead of plain sentence counts,
        with low-confidence counts appended for speakers that have any.
    """
    heading = result.title
    if result.author:
        heading += f" — {result.author}"
    lines = [
        heading,
        f"id: {result.book_id}",
        f"chapters: {len(result.chapters)}, "
        f"total audio: {format_duration(result.total_duration_ms / 1000.0)} "
        f"({result.total_duration_ms} ms)",
    ]
    # Spec 2.0 part 2 (RN1): name the render state and audio entry so a
    # device-rendered bundle (m4a, partial) is recognizable at a glance.
    if result.render_state is not None:
        render_line = f"render: {result.render_state}"
        if result.audio_format is not None:
            render_line += f" ({result.audio_format})"
        rendered = sum(1 for s in result.chapters if s.audio)
        render_line += f", {rendered} of {len(result.chapters)} chapters rendered"
        lines.append(render_line)
    elif result.audio_format == "opus":
        lines.append("audio: Ogg Opus")
    for summary in result.chapters:
        noun = "sentence" if summary.sentence_count == 1 else "sentences"
        lines.append(
            f"[{summary.index}] {summary.title} — "
            f"{format_duration(summary.duration_ms / 1000.0)} "
            f"({summary.duration_ms} ms), {summary.sentence_count} {noun}"
        )
        if summary.pages:
            first_page = summary.pages[0][0]
            last_page = summary.pages[-1][0]
            span = f"{first_page}-{last_page}" if last_page != first_page else f"{first_page}"
            lines.append(f"    pages: {span} ({len(summary.pages)} pages)")
        if summary.samples:
            for sample in summary.samples:
                lines.append(f'    "{sample}"')
        else:
            lines.append("    (no sentences)")
    lines.append("speakers:")
    for name, count in result.speakers.items():
        if not speakers_detail:
            noun = "sentence" if count == 1 else "sentences"
            lines.append(f"  {name}: {count} {noun}")
            continue
        ms = result.speaker_ms.get(name, 0)
        seconds = ms / 1000.0
        line_noun = "line" if count == 1 else "lines"
        entry = f"  {name}: {count} {line_noun}, {seconds:.1f}s ({ms} ms)"
        low = result.speaker_low.get(name, 0)
        if low:
            low_noun = "line" if low == 1 else "lines"
            entry += f", {low} low-confidence {low_noun}"
        lines.append(entry)
    return "\n".join(lines)
