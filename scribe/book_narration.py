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

"""Guarded book narration settings and pronunciation counts."""

import json
from tempfile import NamedTemporaryFile
from pathlib import Path

from audio.narration import Narration
from build import _resolve_selection, script_chapters
from draft_store import read_script
from lock import acquire_work_lock


class Conflict(ValueError):
    pass


def save(work: Path, tuning: Narration, revision: str) -> None:
    with acquire_work_lock(work, cmd="save narration"):
        if Narration.load(work).revision() != revision:
            raise Conflict("Narration changed. Reopen the settings before saving.")
        stream = NamedTemporaryFile(dir=work, delete=False)
        temp = Path(stream.name)
        try:
            with stream:
                stream.write(json.dumps(tuning.payload(), ensure_ascii=False, indent=2).encode())
            temp.replace(work / "narration.json")
        finally:
            temp.unlink(missing_ok=True)


def selection(work: Path, data: dict):
    for field in ("chapters", "pages"):
        if data.get(field) is not None and not isinstance(data[field], str):
            raise ValueError("Use a chapter or page range")
    raw = read_script(work)
    chapters = script_chapters(raw["chapters"])
    selected, _ = _resolve_selection(
        chapters, chapters_spec=data.get("chapters"), pages_spec=data.get("pages")
    )
    if not selected:
        raise ValueError("Select at least one chapter")
    return chapters, selected


def matches(work, tuning, data):
    chapters, selected = selection(work, data)
    inside = set(selected)
    counts = [dict(inside=0, outside=0, other_chapters=[]) for _ in tuning.rules]
    for chapter in chapters:
        hits = [0] * len(counts)
        for sentence in chapter.sentences_in_order():
            tuning.spoken(sentence.text, hits)
        for row, count in zip(counts, hits):
            if chapter.chapter in inside:
                row["inside"] += count
            elif count:
                row["outside"] += count
                row["other_chapters"].append(chapter.chapter)
    return dict(first_chapter=selected[0], counts=counts)
