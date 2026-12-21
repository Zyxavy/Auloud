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

import json
import os

import pytest

from draft_store import IndexedChapters, chapter_counts, read_script, write_script

HEADER = {
    "author": "Zo\xeb",
    "title": "Book",
    "attribution_rules_version": 1,
    "source_sha256": "abc",
}
CHAPTERS = [
    {
        "chapter": 1,
        "title": "\U0001f4da",
        "blocks": [
            {
                "sentences": [
                    {"page": 3, "kind": "narration", "text": " A b "},
                    {"page": 5, "kind": "dialogue", "text": "\t\U0001f4da "},
                ]
            }
        ],
    },
    {"chapter": 2, "title": "End"},
]


def test_round_trip_and_legacy(tmp_path):
    path = tmp_path / "script.json"
    expected = {**HEADER, "chapters": CHAPTERS}
    for _ in range(2):
        write_script(path, HEADER, iter(CHAPTERS))
        assert (
            path.read_bytes()
            == (
                json.dumps(expected, sort_keys=True, ensure_ascii=False, separators=(",", ":"))
                + "\n"
            ).encode()
        )
    script = read_script(tmp_path)
    chapters = script.pop("chapters")
    assert script == HEADER
    assert isinstance(chapters, IndexedChapters)
    assert len(chapters) == 2
    assert chapters[-1] == CHAPTERS[1]
    assert chapters[::-1] == CHAPTERS[::-1]
    assert list(chapters) == list(chapters) == CHAPTERS
    assert chapters.page_ranges == {1: (3, 5)}
    assert chapters.numbers == (1, 2)
    assert chapters.titles == ("\U0001f4da", "End")
    assert chapters.chars == (4, 0)
    assert chapter_counts(chapters, 0) == (1, 1)
    assert chapter_counts(chapters, 1) == (0, 0)
    (tmp_path / "script_meta.json").unlink()
    assert read_script(tmp_path) == expected
    assert chapter_counts(read_script(tmp_path)["chapters"], 0) == (1, 1)


def test_legacy_metadata_without_chapters(tmp_path):
    (tmp_path / "script.json").write_text(json.dumps(HEADER))
    assert read_script(tmp_path) == HEADER


@pytest.mark.parametrize("invalid", [b"{", b"[]", b"null", b'{"version":1}'])
def test_bad_index_falls_back(tmp_path, invalid):
    write_script(tmp_path / "script.json", HEADER, CHAPTERS)
    (tmp_path / "script_meta.json").write_bytes(invalid)
    assert read_script(tmp_path) == {**HEADER, "chapters": CHAPTERS}


def test_corrupt_counts_do_not_hide_dialogue(tmp_path):
    write_script(tmp_path / "script.json", HEADER, CHAPTERS)
    index = tmp_path / "script_meta.json"
    data = json.loads(index.read_bytes())
    data["entries"][0][5] = 0
    index.write_text(json.dumps(data))
    assert chapter_counts(read_script(tmp_path)["chapters"], 0) == (1, 1)


@pytest.mark.parametrize("key,value", [("source_sha256", "xyz"), ("attribution_rules_version", 2)])
def test_preserved_size_and_mtime_do_not_mask_changed_header(tmp_path, key, value):
    path = tmp_path / "script.json"
    write_script(path, HEADER, CHAPTERS)
    stat = path.stat()
    data = json.loads(path.read_bytes())
    data[key] = value
    path.write_bytes(
        (
            json.dumps(data, sort_keys=True, ensure_ascii=False, separators=(",", ":")) + "\n"
        ).encode()
    )
    os.utime(path, ns=(stat.st_atime_ns, stat.st_mtime_ns))
    assert path.stat().st_size == stat.st_size
    assert read_script(tmp_path) == data


def test_open_reader_rejects_replaced_script(tmp_path):
    path = tmp_path / "script.json"
    write_script(path, HEADER, CHAPTERS)
    chapters = read_script(tmp_path)["chapters"]
    assert chapters[0] == CHAPTERS[0]
    write_script(path, HEADER, reversed(CHAPTERS))
    with pytest.raises(ValueError):
        chapters[1]
    assert read_script(tmp_path)["chapters"][1] == CHAPTERS[0]


def test_open_reader_rejects_edited_chapter(tmp_path):
    path = tmp_path / "script.json"
    write_script(path, HEADER, CHAPTERS)
    chapters = read_script(tmp_path)["chapters"]
    stat = path.stat()
    path.write_bytes(path.read_bytes().replace(b"End", b"New"))
    os.utime(path, ns=(stat.st_atime_ns, stat.st_mtime_ns))
    with pytest.raises(ValueError):
        chapters[1]


def test_interrupted_draft_keeps_previous_script(tmp_path):
    def interrupted():
        yield CHAPTERS[1]
        raise OSError("interrupted")

    path = tmp_path / "script.json"
    write_script(path, HEADER, CHAPTERS)
    with pytest.raises(OSError):
        write_script(path, HEADER, interrupted())
    assert list(read_script(tmp_path)["chapters"]) == CHAPTERS
