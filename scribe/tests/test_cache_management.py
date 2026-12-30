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

"""Workspace cache CLI and book lock boundaries."""

import json
import multiprocessing
import os
import sqlite3
import subprocess
import sys
import time
from contextlib import closing
from datetime import datetime, timedelta, timezone
from pathlib import Path

import pytest
from typer.testing import CliRunner

from cli import app
from lock import LOCK_FILENAME, PRUNE_COMMAND, WorkLockError, acquire_work_lock
from tts import cache_management, packed_cache
from tts.cache_management import enforce_budget


def _loose(root: Path, book: str = "one", days: int = 0) -> Path:
    cache = root / book / "cache"
    cache.mkdir(parents=True)
    path = cache / ("a" * 64 + ".flac")
    path.write_bytes(b"audio")
    stamp = time.time() - days * 86400
    os.utime(path, (stamp, stamp))
    return path


def _cli(root: Path, command: str, *args: str) -> str:
    result = CliRunner().invoke(app, ["cache", command, "--work-dir", str(root), *args])
    assert result.exit_code == 0, (result.output, result.exception)
    return result.output


def test_stats_and_preview_leave_files_unchanged(tmp_path):
    cache = _loose(tmp_path).parent
    packed_cache.store(cache, [("b" * 64, b"sample" * 5000)])
    before = {p: p.stat().st_mtime_ns for p in tmp_path.rglob("*")}
    size = packed_cache.disk_bytes(cache) + 5
    assert f"1 loose, 1 packed, {size} bytes" in _cli(tmp_path, "stats")
    preview = _cli(tmp_path, "prune", "--max-gb", "0", "--dry-run")
    assert "Would remove 2 entries, estimated reclaim 30005 bytes" in preview
    assert {p: p.stat().st_mtime_ns for p in tmp_path.rglob("*")} == before
    output = _cli(tmp_path, "prune", "--max-gb", "0")
    after = packed_cache.disk_bytes(cache)
    assert 0 < after < size
    assert f"Removed 2 entries, reclaimed {size - after} bytes" in output
    assert f"{after} bytes over 0" in output


def test_age_and_workspace_budget_only_target_cache_keys(tmp_path):
    old = _loose(tmp_path, "older", days=10)
    recent = _loose(tmp_path, "recent", days=2)
    newest = _loose(tmp_path, "new")
    other = old.with_name("recording.flac")
    other.write_bytes(b"keep")
    _cli(tmp_path, "prune", "--max-gb", str(10 / 1024**3))
    assert not old.exists() and recent.exists() and newest.exists()
    _cli(tmp_path, "prune", "--max-gb", "0", "--older-than-days", "5")
    assert recent.exists()
    _cli(tmp_path, "prune", "--older-than-days", "1")
    assert not recent.exists() and newest.exists()
    assert other.read_bytes() == b"keep"


@pytest.mark.parametrize("value", ["nan", "inf", "-1"])
def test_bad_limit_never_deletes(tmp_path, value):
    path = _loose(tmp_path)
    result = CliRunner().invoke(
        app, ["cache", "prune", "--work-dir", str(tmp_path), "--max-gb", value]
    )
    assert result.exit_code != 0
    assert path.exists()


def test_no_automatic_loose_eviction(tmp_path, monkeypatch):
    path = _loose(tmp_path)
    packed_cache.store(path.parent, [("x", b"test")])
    monkeypatch.setenv("SCRIBE_CACHE_MAX_GB", "0")
    monkeypatch.delenv("SCRIBE_CACHE_FORMAT", raising=False)
    enforce_budget(tmp_path)
    assert packed_cache.entries(path.parent)
    monkeypatch.setenv("SCRIBE_CACHE_FORMAT", "sqlite16")
    enforce_budget(tmp_path)
    assert not packed_cache.entries(path.parent)
    assert path.exists()


@pytest.mark.parametrize("used", ["invalid", float("-inf"), float("inf")])
def test_bad_metadata_skips_only_affected_database(tmp_path, monkeypatch, used):
    bad = _loose(tmp_path, "bad").parent
    good = _loose(tmp_path, "good").parent
    for cache in (bad, good):
        packed_cache.store(cache, [("x", b"test")])
    with closing(sqlite3.connect(bad / packed_cache.DB_NAME)) as db, db:
        db.execute("UPDATE speech SET used=?", (used,))
    monkeypatch.setenv("SCRIBE_CACHE_FORMAT", "sqlite16")
    monkeypatch.setenv("SCRIBE_CACHE_MAX_GB", "0")
    enforce_budget(tmp_path)
    assert packed_cache.entries(bad)
    assert not packed_cache.entries(good)
    assert "invalid packed cache metadata" in _cli(tmp_path, "stats")


def test_prune_skips_live_and_mid_write_locks(tmp_path):
    path = _loose(tmp_path)
    other = _loose(tmp_path, "two")
    book = path.parent.parent
    with acquire_work_lock(book, cmd="build") as held:
        with pytest.raises(WorkLockError):
            acquire_work_lock(book, cmd=PRUNE_COMMAND)
        assert "1 locked" in _cli(tmp_path, "prune", "--max-gb", "0")
        assert held.path.exists() and path.exists() and not other.exists()
    lock = book / LOCK_FILENAME
    lock.write_bytes(b"")
    for command in (PRUNE_COMMAND, "build"):
        with pytest.raises(WorkLockError):
            acquire_work_lock(book, cmd=command)
    assert lock.read_bytes() == b"" and path.exists()
    os.utime(lock, (1, 1))
    with acquire_work_lock(book, cmd="build"):
        pass


def test_render_cannot_start_during_eviction(tmp_path, monkeypatch):
    cache = _loose(tmp_path).parent
    packed_cache.store(cache, [("key", b"audio")])
    evict = packed_cache.evict

    def concurrent_render(folder, keys):
        with pytest.raises(WorkLockError):
            acquire_work_lock(folder.parent, cmd="build")
        return evict(folder, keys)

    monkeypatch.setattr(packed_cache, "evict", concurrent_render)
    _cli(tmp_path, "prune", "--max-gb", "0")
    assert not packed_cache.entries(cache)
    assert not (cache.parent / LOCK_FILENAME).exists()


def test_render_wins_lock_after_inventory(tmp_path, monkeypatch):
    path = _loose(tmp_path)
    held = []

    def start_render(book, *, cmd):
        held.append(acquire_work_lock(book, cmd="build"))
        return acquire_work_lock(book, cmd=cmd)

    monkeypatch.setattr(cache_management, "acquire_work_lock", start_render)
    try:
        output = _cli(tmp_path, "prune", "--max-gb", "0")
        assert "0 locked books" in output and "Skipped locked book one" in output
        assert path.exists() and held[0].path.exists()
    finally:
        for lock in held:
            lock.release()


def test_never_follow_linked_cache(tmp_path):
    outside = _loose(tmp_path / "outside")
    book = tmp_path / "workspace" / "book"
    book.mkdir(parents=True)
    try:
        (book / "cache").symlink_to(outside.parent, target_is_directory=True)
    except OSError as exc:
        pytest.skip(f"Cannot create directory link: {exc}")
    _cli(book.parent, "prune", "--max-gb", "0")
    assert outside.exists()


def _dead_owner(book):
    with subprocess.Popen([sys.executable, "-c", "pass"]) as child:
        child.wait()
    path = book / LOCK_FILENAME
    path.write_text(json.dumps({"pid": child.pid, "cmd": "build"}), encoding="utf-8")
    return path


def test_dead_owner_is_recovered_only_on_real_prune(tmp_path):
    audio = _loose(tmp_path)
    path = _dead_owner(audio.parent.parent)
    before = path.read_bytes(), path.stat().st_mtime_ns
    assert "0 locked" in _cli(tmp_path, "stats")
    assert "Would remove 1" in _cli(tmp_path, "prune", "--max-gb", "0", "--dry-run")
    assert (path.read_bytes(), path.stat().st_mtime_ns) == before
    assert audio.exists()
    _cli(tmp_path, "prune", "--max-gb", "0")
    assert not path.exists() and not audio.exists()


def test_live_render_over_24_hours_protected(tmp_path, monkeypatch):
    from ui.books import is_rendering

    audio = _loose(tmp_path)
    book = audio.parent.parent
    started = datetime.now(timezone.utc) - timedelta(days=2)
    monkeypatch.setattr("lock._pid_start_time", lambda pid: started.timestamp() - 100)
    owner = {"pid": os.getppid(), "started_at": started.isoformat(), "cmd": "build"}
    lock = book / LOCK_FILENAME
    lock.write_text(json.dumps(owner), encoding="utf-8")
    assert is_rendering(book)
    for command in ("build", PRUNE_COMMAND):
        with pytest.raises(WorkLockError):
            acquire_work_lock(book, cmd=command)
    _cli(tmp_path, "prune", "--max-gb", "0")
    assert audio.exists() and json.loads(lock.read_text(encoding="utf-8")) == owner


def test_old_and_nested_handles_cannot_release_another_lock(tmp_path):
    first = acquire_work_lock(tmp_path, cmd="build")
    with acquire_work_lock(tmp_path, cmd="draft") as nested:
        assert not nested.owned
    assert first.path.exists()
    first.release()
    with acquire_work_lock(tmp_path, cmd=PRUNE_COMMAND) as second:
        first.release()
        assert second.path.exists()


def test_linked_lock_is_never_recovered(tmp_path):
    audio = _loose(tmp_path)
    book = audio.parent.parent
    target = _dead_owner(tmp_path)
    path = book / LOCK_FILENAME
    path.hardlink_to(target)
    with pytest.raises(WorkLockError):
        acquire_work_lock(book, cmd="build")
    _cli(tmp_path, "prune", "--max-gb", "0")
    assert path.samefile(target) and audio.exists()


def _contend(book, command, start, results, release):
    start.wait(timeout=30)
    try:
        with acquire_work_lock(book, cmd=command):
            results.put(os.getpid())
            release.wait(timeout=30)
    except WorkLockError:
        results.put(None)


def test_stale_recovery_allows_only_one_process(tmp_path):
    path = _dead_owner(tmp_path)
    ctx = multiprocessing.get_context("spawn")
    start, results, release = ctx.Barrier(2), ctx.Queue(), ctx.Event()
    workers = [
        ctx.Process(target=_contend, args=(tmp_path, command, start, results, release))
        for command in ("build", PRUNE_COMMAND)
    ]
    for worker in workers:
        worker.start()
    try:
        owners = [results.get(timeout=30), results.get(timeout=30)]
        assert owners.count(None) == 1
        assert json.loads(path.read_text(encoding="utf-8"))["pid"] in owners
    finally:
        release.set()
        for worker in workers:
            worker.join(timeout=30)
    assert all(worker.exitcode == 0 for worker in workers)
    assert not path.exists()
