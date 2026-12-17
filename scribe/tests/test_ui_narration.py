"""The desktop can compare a passage before changing the book."""

import io
import wave
import numpy as np

from draft import book_id_for_file, run_draft
from test_build import _make_epub
from test_ui_cast import _api_client, _auth, LOCAL


def test_compare_count_save_and_restore_narration(tmp_path, monkeypatch):
    from ui import scene

    source = _make_epub(tmp_path / "book.epub", ["Alice", "Room"])
    run_draft(source, work_root=tmp_path / ".scribe")
    book, _ = book_id_for_file(source)
    work = tmp_path / ".scribe" / book
    script = (work / "script.json").read_bytes()
    calls = []

    class Engine:
        sample_rate = 24000
        engine_version = "test-preview"

        def synth(self, text, voice, speed):
            calls.append(text)
            return np.full(12000, 0.2, dtype=np.float32)

    monkeypatch.setattr(scene, "load_preview_engine", lambda *_: Engine())
    client, token = _api_client(tmp_path)
    headers = _auth(token)
    url = f"/api/books/{book}/narration"
    original = client.get(url, headers=LOCAL).json()
    assert original["profile"] == "default" and original["rules"] == []
    draft = dict(
        original,
        chapters="1",
        rules=[{"match": "Alice", "say": "Al iss"}, {"match": "room", "say": "rume"}],
    )
    assert client.put(url, json=draft, headers=LOCAL).status_code == 403
    matches = client.post(url + "/matches", json=draft, headers=headers)
    assert matches.status_code == 200, matches.text
    first, second = matches.json()["counts"]
    assert first["inside"] > 0 and first["outside"] == 0
    assert second["inside"] == 0 and second["outside"] > 0 and second["other_chapters"] == [2]
    for invalid in (
        {"chapter": 2},
        {"count": 9},
        {"sid": 0},
        {"chapter": True},
        {"rules": [{"match": "A", "say": "<break/>"}]},
    ):
        assert (
            client.post(url + "/preview", json=draft | invalid, headers=headers).status_code == 400
        )
    assert calls == []
    sizes = []
    for profile in ["default", "natural", "dramatic", "fast"]:
        audio = client.post(url + "/preview", json=dict(draft, profile=profile), headers=headers)
        assert audio.status_code == 200, audio.text
        assert audio.headers["content-type"] == "audio/wav"
        with wave.open(io.BytesIO(audio.content), "rb") as stream:
            sizes.append(stream.getnframes())
        if profile == "default":
            assert any("Al iss" in text for text in calls)
            calls.clear()
        else:
            assert not calls
    assert len(set(sizes)) == 4
    assert client.get(url, headers=LOCAL).json() == original
    saved = client.put(url, json=dict(draft, profile="natural"), headers=headers)
    assert saved.status_code == 200, saved.text
    assert client.get(url, headers=LOCAL).json()["rules"] == draft["rules"]
    assert client.put(url, json=original, headers=headers).status_code == 409
    restored = client.put(
        url, json=dict(original, revision=saved.json()["revision"]), headers=headers
    )
    assert restored.json() == original
    assert (work / "script.json").read_bytes() == script
