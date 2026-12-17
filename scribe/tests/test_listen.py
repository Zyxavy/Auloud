# Auloud Scribe: turns ebooks into multi-voice audiobooks (PC tool).
# Copyright (C) 2026 Zyxavy
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU Affero General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.

"""Behavior tests for listening to chapters during a Scribe build."""

from __future__ import annotations

import json
import threading
from pathlib import Path

import numpy as np
import pytest

from build import BuildStoppedError, run_build
from draft import book_id_for_file
from test_build import FakeEngine, _make_epub, _needs_ffmpeg
from tts.base import TTSEngine


def _run(
    root: Path,
    *,
    mode: str = "listen",
    position: int | None = None,
    engine: TTSEngine | None = None,
    stop_event: threading.Event | None = None,
    selected: str = "1-4",
):
    return run_build(
        root / "book.epub",
        work_root=root / "work",
        out_dir=root / "out",
        engine=engine or FakeEngine(),
        chapters=selected,
        mode=mode,
        position=position,
        preview_dir=root / "job",
        stop_event=stop_event,
        show_progress=False,
    )


def _fixture(root: Path, count: int = 4) -> None:
    _needs_ffmpeg()
    root.mkdir(parents=True, exist_ok=True)
    _make_epub(root / "book.epub", [f"Chapter {i}" for i in range(1, count + 1)])


def _chapter_order(events: list[dict]) -> list[int]:
    return [int(event["chapter"]) for event in events if event["event"] == "chapter_done"]


def _states(root: Path) -> list[dict]:
    from ui.listening import chapters

    book_id, _ = book_id_for_file(root / "book.epub")
    return chapters(root / "job", root / "work" / book_id)


def test_continue_starts_at_position_then_wraps_through_selected_chapters(tmp_path: Path) -> None:
    _fixture(tmp_path)
    events: list[dict] = []

    run_build(
        tmp_path / "book.epub",
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        engine=FakeEngine(),
        chapters="2-4",
        mode="continue",
        position=3,
        preview_dir=tmp_path / "job",
        progress_listener=events.append,
        show_progress=False,
    )

    assert _chapter_order(events) == [3, 4, 2]
    assert [row["chapter"] for row in _states(tmp_path)] == [3, 4, 2]


def test_continue_position_outside_selection_starts_with_first_selected(tmp_path: Path) -> None:
    _fixture(tmp_path)
    events: list[dict] = []

    run_build(
        tmp_path / "book.epub",
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        engine=FakeEngine(),
        chapters="2-4",
        mode="continue",
        position=1,
        preview_dir=tmp_path / "job",
        progress_listener=events.append,
        show_progress=False,
    )

    assert _chapter_order(events) == [2, 3, 4]


def test_listen_mode_starts_with_first_selected_chapter(tmp_path: Path) -> None:
    _fixture(tmp_path)
    events: list[dict] = []
    run_build(
        tmp_path / "book.epub",
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        engine=FakeEngine(),
        chapters="2-4",
        mode="listen",
        preview_dir=tmp_path / "job",
        progress_listener=events.append,
        show_progress=False,
    )

    assert _chapter_order(events)[0] == 2
    rows = _states(tmp_path)
    assert [(row["chapter"], row["state"]) for row in rows] == [
        (2, "ready"),
        (3, "ready"),
        (4, "ready"),
    ]


def test_single_chapter_listen_build_has_one_ready_preview(tmp_path: Path) -> None:
    _fixture(tmp_path, count=1)

    _run(tmp_path, selected="1")

    assert [(row["chapter"], row["state"]) for row in _states(tmp_path)] == [(1, "ready")]


def test_listen_reuses_cached_first_chapter_for_preview(tmp_path: Path) -> None:
    _fixture(tmp_path)
    run_build(
        tmp_path / "book.epub",
        work_root=tmp_path / "work",
        out_dir=tmp_path / "first-out",
        engine=FakeEngine(),
        chapters="1-4",
        show_progress=False,
    )
    engine = FakeEngine()

    _run(tmp_path, engine=engine)

    assert engine.calls == []
    assert _states(tmp_path)[0]["state"] == "ready"


def test_stop_does_not_publish_an_unfinished_chapter_or_export(tmp_path: Path) -> None:
    _fixture(tmp_path)
    stop = threading.Event()

    class StopsDuringSpeech(FakeEngine):
        def synth(self, text: str, voice: str, speed: float) -> np.ndarray:
            stop.set()
            return super().synth(text, voice, speed)

    with pytest.raises(BuildStoppedError):
        _run(tmp_path, engine=StopsDuringSpeech(), stop_event=stop)

    rows = _states(tmp_path)
    assert rows[0]["state"] in {"rendering", "pending"}
    assert not (tmp_path / "out" / "manifest.json").exists()
    assert not list((tmp_path / "job").glob("*.mp3"))


def test_failed_chapter_is_reported_and_later_preview_can_finish(tmp_path: Path) -> None:
    _fixture(tmp_path)

    class FailsFirst(FakeEngine):
        def synth(self, text: str, voice: str, speed: float) -> np.ndarray:
            if "Chapter 1" in text:
                raise RuntimeError("first chapter failed")
            return super().synth(text, voice, speed)

    _run(tmp_path, engine=FailsFirst())

    rows = _states(tmp_path)
    assert rows[0]["state"] == "failed"
    assert rows[1]["state"] == "ready"


def test_continue_final_bundle_is_published_in_source_order(tmp_path: Path) -> None:
    _fixture(tmp_path)
    events: list[dict] = []

    run_build(
        tmp_path / "book.epub",
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        engine=FakeEngine(),
        mode="continue",
        position=3,
        preview_dir=tmp_path / "job",
        progress_listener=events.append,
        show_progress=False,
    )

    assert _chapter_order(events) == [3, 4, 1, 2]
    manifest = json.loads((tmp_path / "out" / "manifest.json").read_text(encoding="utf-8"))
    assert [chapter.get("source_index", chapter["index"]) for chapter in manifest["chapters"]] == [
        1,
        2,
        3,
        4,
    ]


def test_listening_returns_validated_mp3_bytes_and_recast_invalidates_preview(
    tmp_path: Path,
) -> None:
    _fixture(tmp_path)
    _run(tmp_path)
    from ui.listening import listen

    book_id, _ = book_id_for_file(tmp_path / "book.epub")
    work_dir = tmp_path / "work" / book_id
    audio = listen(tmp_path / "job", work_dir, 1)
    assert audio.startswith(b"ID3") or audio[:2] == b"\xff\xfb"

    path = work_dir / "render/audio/ch001.mp3"
    path.write_bytes(audio[:-1])
    with pytest.raises(ValueError):
        listen(tmp_path / "job", work_dir, 1)
    path.write_bytes(audio)
    cast = work_dir / "cast.yaml"
    cast.write_text(cast.read_text(encoding="utf-8") + "\n# recast\n", encoding="utf-8")
    with pytest.raises(ValueError):
        listen(tmp_path / "job", work_dir, 1)


def test_playback_api_rejects_unselected_and_cancelled_audio(tmp_path):
    from test_ui_jobs import FakeSpawner, LOCAL, _api_client, _auth, _wait_job

    _fixture(tmp_path)
    source = tmp_path / "book.epub"
    book_id, _ = book_id_for_file(source)
    client, token, _ = _api_client(tmp_path, FakeSpawner(tmp_path, [{"review": True}]))
    headers = _auth(token)
    build = f"/api/books/{book_id}/build"
    for invalid in ({"mode": "invalid"}, {"position": True}):
        assert client.post(build, json=invalid, headers=headers).status_code == 400
    queued = client.post(
        build, json={"chapters": "2-3", "mode": "continue", "position": 3}, headers=headers
    )
    job = queued.json()["job_id"]
    _wait_job(client, job, headers, {"paused"})
    run_build(
        source,
        work_root=tmp_path / ".scribe",
        out_dir=tmp_path / "out",
        chapters="2-3",
        mode="continue",
        position=3,
        preview_dir=tmp_path / "jobs" / job,
        engine=FakeEngine(),
        show_progress=False,
    )
    base = f"/api/jobs/{job}"
    path = base + "/chapters/3/listen"
    assert client.get(base + "/chapters", headers=LOCAL).json()["chapters"] == [
        {"chapter": 3, "state": "ready"},
        {"chapter": 2, "state": "ready"},
    ]
    assert client.post(path, headers=LOCAL).status_code == 403
    assert client.post(base + "/chapters/4/listen", headers=headers).status_code == 409
    response = client.post(path, headers=headers)
    assert response.status_code == 200 and response.headers["content-type"] == "audio/mpeg"
    assert response.headers["cache-control"] == "no-store"
    assert client.post(base + "/cancel", headers=headers).status_code == 200
    assert client.get(base + "/chapters", headers=LOCAL).json()["chapters"] == []
    assert client.post(path, headers=headers).status_code == 409
    assert (
        tmp_path / ".scribe" / book_id / "render/audio/ch003.mp3"
    ).read_bytes() == response.content
