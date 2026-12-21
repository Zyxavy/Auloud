# SPDX-License-Identifier: AGPL-3.0-or-later

import json

import pytest
import yaml

from draft_store import IndexedChapters, read_script, write_script
from ui.books import get_book_detail
from ui.cast import cast_impact
from ui.narration import selection


CAST = {
    "narrator": {"engine": "kokoro", "voice": "am_onyx", "speed": 1.0},
    "characters": {"Alice": {"voice": "af_bella", "speed": 1.0}},
}


@pytest.fixture
def draft(tmp_path, monkeypatch):
    work = tmp_path / ".scribe" / "book"
    work.mkdir(parents=True)
    chapters = []
    for number in range(1, 5):
        line = dict(sid=1, speaker="narrator", text=" A pause. ", kind="narration")
        if number % 2 == 0:
            line.update(
                speaker="Alice",
                text=f"Hello {number}",
                kind="dialogue",
                confidence="low",
                quote=dict(chapter=number, block=1, quote=1),
            )
        chapters.append(
            dict(
                spec_version="1.0",
                chapter=number,
                title=f"Chapter {number}",
                blocks=[dict(id=1, type="para", sentences=[line])],
            )
        )
    write_script(work / "script.json", {"title": "Book"}, chapters)
    (work / "cast.yaml").write_text(yaml.safe_dump(CAST), encoding="utf8")
    reads = []
    load = IndexedChapters.__getitem__

    def record(self, index):
        chapter = load(self, index)
        reads.append(chapter["chapter"])
        return chapter

    monkeypatch.setattr(IndexedChapters, "__getitem__", record)
    return work, reads


def test_detail_and_narration_selection(tmp_path, draft):
    work, reads = draft
    detail = get_book_detail(tmp_path, "book")
    assert detail["total_sentences"] == 4
    assert detail["chapters"][-1]["title"] == "Chapter 4"
    chapters, selected = selection(work, {"chapters": "3-4"})
    assert reads == []
    assert chapters[selected[0] - 1].title == "Chapter 3"
    assert reads == [3]


@pytest.mark.parametrize(
    "role, expected",
    [
        ("Alice", {"chapters": [2, 4], "quotes": 2}),
        ("narrator", {"chapters": [1, 3], "quotes": 0}),
    ],
)
def test_cast_impact(draft, role, expected):
    work, reads = draft
    changed = {**CAST, "characters": {"Alice": {"voice": "af_heart", "speed": 1.0}}}
    if role == "narrator":
        changed = {**CAST, "narrator": {**CAST["narrator"], "speed": 1.2}}
    legacy = json.loads((work / "script.json").read_bytes())
    assert cast_impact(CAST, changed, legacy) == expected
    assert cast_impact(CAST, changed, read_script(work)) == expected
    assert reads == ([2, 4] if role == "Alice" else [1, 2, 3, 4])


def test_scene_quotes_and_cast(tmp_path, draft):
    pytest.importorskip("fastapi")
    pytest.importorskip("httpx")
    from fastapi.testclient import TestClient
    from ui.app import create_app

    work, reads = draft
    client = TestClient(create_app(tmp_path, token="test"), base_url="http://127.0.0.1:8137")
    base = "/api/books/book"
    scene = client.get(f"{base}/quotes/4/1/1/scene").json()
    assert scene["lines"] == [{"text": "Hello 4", "speaker": "Alice", "selected": True}]
    assert reads == [4]
    reads.clear()
    url = f"{base}/quotes?page=2&per_page=1&confidence=low&speaker=Alice"
    page = client.get(url).json()
    assert page["total"] == 2
    assert [q["text"] for q in page["quotes"]] == ["Hello 4"]
    assert reads == [2, 4]
    reads.clear()
    cast = client.get(f"{base}/cast").json()
    assert cast["stats"][0]["lines"] == 2
    assert cast["quotes_total"] == cast["low_confidence_total"] == 2
    assert reads == [2, 4]
    (work / "script_meta.json").rename(work / "unused-index")
    assert client.get(url).json() == page
    assert client.get(f"{base}/cast").json() == cast


def test_targeted_suggestion_skips_overridden_quote(draft):
    from text.speaker_suggestions import review_quotes

    work, reads = draft
    cast = {**CAST, "overrides": [dict(chapter=4, block=1, quote=1, speaker="Alice")]}
    assert review_quotes(read_script(work), cast, model="unused", limit=1, target=(4, 1, 1)) == []
    assert reads == [4]
