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

import json
import os
from concurrent.futures import ThreadPoolExecutor
from threading import Event

import pytest

from cast_edit import CastConflictError, CastPatchError, cast_state, mutate_cast
from lock import WorkLockError, acquire_work_lock
from text.cast import default_multivoice_cast, write_cast
from workspace import book_snapshots


@pytest.fixture
def book(tmp_path):
    work = tmp_path / ".scribe" / "demo"
    work.mkdir(parents=True)
    write_cast(work / "cast.yaml", default_multivoice_cast())
    (work / "script.json").write_text('{"chapters":[]}')
    return work


OPS = [{"op": "set_speed", "character": "narrator", "speed": 1.25}]


@pytest.mark.parametrize("state", ["queued", "running", "paused"])
def test_snapshot_never_recovers_or_starts_jobs(tmp_path, book, state):
    folder = tmp_path / "jobs" / "one"
    folder.mkdir(parents=True)
    path = folder / "job.json"
    path.write_text(json.dumps(dict(id="one", book_id="demo", state=state, pid=99999999)))
    before = {p: p.stat().st_mtime_ns for p in tmp_path.rglob("*")}
    status = book_snapshots(tmp_path, "demo")[0]
    assert status["reserved"] and status["jobs"][0]["state"] == state
    assert {p: p.stat().st_mtime_ns for p in tmp_path.rglob("*")} == before
    with pytest.raises(WorkLockError):
        mutate_cast(tmp_path, "demo", ops=OPS, expected_revision=status["cast_revision"])


def test_revision_and_anchor_rollback(tmp_path, book):
    original = cast_state(book)
    path = book / "cast.yaml"
    path.write_bytes(path.read_bytes() + b"# user edit\n")
    os.utime(path, (original.mtime, original.mtime))
    saved = path.read_bytes()
    with pytest.raises(CastConflictError):
        mutate_cast(tmp_path, "demo", ops=OPS, expected_revision=original.revision)
    invalid = dict(op="add_override", chapter=1, block=0, quote=1, speaker="narrator")
    with pytest.raises(CastPatchError, match="Unknown draft quote"):
        mutate_cast(
            tmp_path, "demo", ops=OPS + [invalid], expected_revision=cast_state(book).revision
        )
    assert path.read_bytes() == saved


def test_replace_failure_and_live_lock(tmp_path, book, monkeypatch):
    path = book / "cast.yaml"
    before = path.read_bytes()
    revision = cast_state(book).revision
    with acquire_work_lock(book, cmd="build"):
        with pytest.raises(WorkLockError):
            mutate_cast(tmp_path, "demo", ops=OPS, expected_revision=revision)

    def fail(src, dst):
        assert src.parent == book and dst == path
        raise PermissionError("busy")

    monkeypatch.setattr(os, "replace", fail)
    with pytest.raises(PermissionError, match="busy"):
        mutate_cast(tmp_path, "demo", ops=OPS, expected_revision=revision)
    assert path.read_bytes() == before
    assert sorted(p.name for p in book.iterdir()) == ["cast.yaml", "script.json"]


@pytest.mark.parametrize("method", ["put", "patch"])
def test_helper_and_revision_writer(tmp_path, book, monkeypatch, method):
    pytest.importorskip("fastapi")
    from fastapi.testclient import TestClient
    from ui.app import create_app

    client = TestClient(create_app(tmp_path, token="test"))
    initial = cast_state(book)
    entered, resume = Event(), Event()
    replace = os.replace

    def pause(src, dst):
        if dst == book / "cast.yaml":
            entered.set()
            assert resume.wait(10)
        replace(src, dst)

    monkeypatch.setattr(os, "replace", pause)
    body = {"expected_mtime": initial.mtime}
    if method == "put":
        body["cast"] = initial.cast
        initial.cast["narrator"]["speed"] = 1.4
    else:
        body["ops"] = [dict(OPS[0], speed=1.4)]

    def save():
        return client.request(
            method,
            "/api/books/demo/cast",
            json=body,
            headers={"host": "127.0.0.1:8137", "X-Auloud-Token": "test"},
        )

    with ThreadPoolExecutor(max_workers=1) as pool:
        writer = pool.submit(
            mutate_cast, tmp_path, "demo", ops=OPS, expected_revision=initial.revision
        )
        try:
            assert entered.wait(10)
            assert save().json()["rule"] == "work-lock-held"
        finally:
            resume.set()
        _, after = writer.result()
    assert save().json()["rule"] == "conflict"
    assert cast_state(book).cast["narrator"]["speed"] == 1.25
    body["expected_mtime"] = after.mtime
    response = save()
    assert response.status_code == 200, response.text
    with pytest.raises(CastConflictError):
        mutate_cast(tmp_path, "demo", ops=OPS, expected_revision=after.revision)


@pytest.mark.parametrize("key", ["..", "../x", "C:book", "x:stream", "x\\y", "NUL", "x."])
def test_bad_identity(tmp_path, key):
    with pytest.raises(ValueError, match="path-traversal"):
        book_snapshots(tmp_path, key)


def test_link_escape(tmp_path):
    workspace = tmp_path / "workspace"
    base = workspace / ".scribe"
    base.mkdir(parents=True)
    outside = tmp_path / "outside"
    outside.mkdir()
    link = base / "demo"
    if os.name == "nt":
        import _winapi

        _winapi.CreateJunction(str(outside), str(link))
    else:
        link.symlink_to(outside, target_is_directory=True)
    with pytest.raises(ValueError, match="path-traversal"):
        book_snapshots(workspace, "demo")
    with pytest.raises(ValueError, match="path-traversal"):
        mutate_cast(workspace, "demo", ops=OPS, expected_revision="old")


def test_custom_layout(tmp_path, book):
    custom = tmp_path / "custom"
    book.rename(custom)
    record = book_snapshots(tmp_path, "demo", custom)[0]
    assert record["work_dir"] == "custom"
    mutate_cast(
        tmp_path,
        "demo",
        work_dir=custom.relative_to(tmp_path),
        ops=OPS,
        expected_revision=record["cast_revision"],
    )
    assert cast_state(custom).cast["narrator"]["speed"] == 1.25
    with pytest.raises(ValueError, match="path-traversal"):
        book_snapshots(tmp_path, "demo", tmp_path.parent)


def test_cast_symlink_escape(tmp_path, book):
    source = book / "cast.yaml"
    outside = tmp_path / "outside"
    source.rename(outside)
    try:
        source.symlink_to(outside)
    except OSError as exc:
        pytest.skip(f"Cannot create file symlink: {exc}")
    with pytest.raises(ValueError, match="path-traversal"):
        book_snapshots(tmp_path, "demo")
    with pytest.raises(ValueError, match="path-traversal"):
        mutate_cast(tmp_path, "demo", ops=OPS, expected_revision="old")


def test_nested_work_requires_same_thread(book):
    with acquire_work_lock(book, cmd="build"):
        with acquire_work_lock(book, cmd="draft") as nested:
            assert not nested.owned
        with ThreadPoolExecutor(max_workers=1) as pool:
            with pytest.raises(WorkLockError):
                pool.submit(acquire_work_lock, book, cmd="draft").result()
