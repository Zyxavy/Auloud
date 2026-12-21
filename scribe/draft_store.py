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

"""Seekable draft chapters. script.json remains authoritative if its index is stale."""

from __future__ import annotations

import json
import os
import uuid
from collections.abc import Iterable, Sequence
from hashlib import sha256
from pathlib import Path
from typing import NamedTuple


class _Entry(NamedTuple):
    offset: int
    length: int
    digest: str
    number: int
    narration: int
    dialogue: int
    first_page: int | None
    last_page: int | None
    title: str
    chars: int


def _encode(value: object) -> bytes:
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()


def _envelope(metadata: dict) -> tuple[bytes, bytes]:
    # Split at the only top-level chapters key, preserving the original sorted JSON.
    before = {key: value for key, value in metadata.items() if key < "chapters"}
    after = {key: value for key, value in metadata.items() if key > "chapters"}
    return (
        _encode(before)[:-1] + (b"," if before else b"") + b'"chapters":[',
        b"]" + (b"," if after else b"") + _encode(after)[1:] + b"\n",
    )


def _summary(chapter: dict):
    narration = dialogue = chars = 0
    first = last = None
    for block in chapter.get("blocks") or ():
        if not isinstance(block, dict):
            continue
        for sentence in block.get("sentences") or ():
            if not isinstance(sentence, dict):
                continue
            text = sentence.get("text")
            if isinstance(text, str):
                chars += len(text.strip())
            if sentence.get("kind") == "dialogue":
                dialogue += 1
            else:
                narration += 1
            page = sentence.get("page")
            if isinstance(page, int):
                first = min(first, page) if first is not None else page
                last = max(last, page) if last is not None else page
    return narration, dialogue, first, last, str(chapter.get("title") or ""), chars


def _identity(stat: os.stat_result) -> list[int]:
    return [stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime_ns, stat.st_ctime_ns]


def write_script(path: Path, metadata: dict, chapters: Iterable[dict]) -> None:
    """Publish the script first. A crash before index publication leaves a legacy draft."""
    prefix, suffix = _envelope(metadata)
    index = path.with_name("script_meta.json")
    tmp = path.with_name(f".{path.name}.{uuid.uuid4().hex}.tmp")
    tmp_index = index.with_name(f".{index.name}.{uuid.uuid4().hex}.tmp")
    entries = []
    try:
        with tmp.open("wb") as stream:
            stream.write(prefix)
            for number, chapter in enumerate(chapters, 1):
                if entries:
                    stream.write(b",")
                raw = _encode(chapter)
                entries.append(
                    _Entry(
                        stream.tell(),
                        len(raw),
                        sha256(raw).hexdigest(),
                        chapter.get("chapter", number),
                        *_summary(chapter),
                    )
                )
                stream.write(raw)
            stream.write(suffix)
            original = os.fstat(stream.fileno())
        tmp.replace(path)
        with path.open("rb") as stream:
            current = os.fstat(stream.fileno())
        if not os.path.samestat(original, current):
            return
        data = {
            "version": 1,
            "identity": _identity(current),
            "metadata": metadata,
            "chapter_count": len(entries),
            "total_sentences": sum(e.narration + e.dialogue for e in entries),
            "entries": entries,
        }
        data["checksum"] = sha256(_encode(data)).hexdigest()
        tmp_index.write_bytes(_encode(data) + b"\n")
        tmp_index.replace(index)
    finally:
        tmp.unlink(missing_ok=True)
        tmp_index.unlink(missing_ok=True)


class IndexedChapters(Sequence[dict]):
    """Reopen for each lookup so idle readers never block draft replacement on Windows."""

    def __init__(self, path: Path, identity: list[int], entries: list[_Entry]):
        self._path = path
        self._identity = identity
        self._entries = entries
        self.numbers = tuple(e.number for e in entries)
        self.titles = tuple(e.title for e in entries)
        self.chars = tuple(e.chars for e in entries)
        self.page_ranges = {
            e.number: (e.first_page, e.last_page)
            for e in entries
            if e.first_page is not None and e.last_page is not None
        }

    def __len__(self) -> int:
        return len(self._entries)

    def __getitem__(self, index):
        if isinstance(index, slice):
            return [self[i] for i in range(*index.indices(len(self)))]
        entry = self._entries[index]
        with self._path.open("rb") as stream:
            if _identity(os.fstat(stream.fileno())) != self._identity:
                raise ValueError("script.json changed during draft read")
            stream.seek(entry.offset)
            raw = stream.read(entry.length)
        if sha256(raw).hexdigest() != entry.digest:
            raise ValueError("script.json chapter checksum mismatch")
        return json.loads(raw)


def chapter_counts(chapters: Sequence[dict], index: int) -> tuple[int, int]:
    """Return narration and dialogue sentence counts at a zero-based position."""
    if isinstance(chapters, IndexedChapters):
        entry = chapters._entries[index]
        return entry.narration, entry.dialogue
    return _summary(chapters[index])[:2]


def _indexed(path: Path) -> dict | None:
    data = json.loads(path.with_name("script_meta.json").read_bytes())
    checksum = data.pop("checksum")
    if data["version"] != 1 or sha256(_encode(data)).hexdigest() != checksum:
        return None
    metadata = data["metadata"]
    prefix, suffix = _envelope(metadata)
    with path.open("rb") as stream:
        if _identity(os.fstat(stream.fileno())) != data["identity"]:
            return None
        if stream.read(len(prefix)) != prefix:
            return None
        stream.seek(-len(suffix), os.SEEK_END)
        if stream.read() != suffix:
            return None
    entries = [_Entry(*row) for row in data["entries"]]
    return {**metadata, "chapters": IndexedChapters(path, data["identity"], entries)}


def read_script(work_dir: Path) -> dict:
    """Read indexed metadata and defer chapter parsing, or load a legacy draft."""
    path = work_dir / "script.json"
    try:
        script = _indexed(path)
    except (OSError, ValueError, KeyError, TypeError, AttributeError, RecursionError):
        script = None
    if script is not None:
        return script
    script = json.loads(path.read_bytes())
    if not isinstance(script, dict) or not isinstance(script.get("chapters", []), list):
        raise ValueError("invalid script.json draft")
    return script
