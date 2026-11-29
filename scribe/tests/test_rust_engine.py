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

"""Rust orchestrator handoff: manifest shape, launcher failures, worker startup.

The Rust binary is not built here, so these cover the Python side of the
contract: the manifest keys `Manifest` in `main.rs` requires, the launcher
surfacing a missing binary, and a worker refusing to claim ready when the
engine cannot load (which would otherwise report a silent no-op build).
"""

from __future__ import annotations

import json
import os
import subprocess
import sys
from pathlib import Path

import pytest

import cli
import rust_engine
from manifest import write_manifest
from typer.testing import CliRunner
from build import run_build
from test_build import FakeEngine, _make_epub, _needs_ffmpeg

SCRIBE_DIR = Path(__file__).resolve().parent.parent


def test_manifest_has_every_key_the_rust_side_requires(tmp_path: Path) -> None:
    chapters = [
        {
            "index": 1,
            "title": "Chapter One",
            "sentences": [{"sid": 0, "text": "Hi.", "voice": "am_adam", "speed": 1.0}],
        }
    ]
    path = write_manifest(
        tmp_path / "build_manifest.json",
        book_id="book",
        chapters=chapters,
        models_dir="models",
        device="cpu",
        cache_dir="cache",
        workers=2,
        batch_size=32,
    )
    data = json.loads(path.read_text(encoding="utf-8"))
    assert set(data) == {
        "v",
        "book_id",
        "models_dir",
        "device",
        "cache_dir",
        "workers",
        "batch_size",
        "chapters",
    }
    assert data["v"] == 1
    assert data["chapters"] == chapters


def test_launcher_raises_when_the_binary_is_missing(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: None)
    with pytest.raises(RuntimeError, match="not found"):
        rust_engine.run_rust_build(
            book_id="book",
            chapters=[],
            models_dir="models",
            device="cpu",
            work_dir=".",
            cache_dir="cache",
        )


def test_worker_exits_non_zero_when_the_engine_cannot_load(tmp_path: Path) -> None:
    """No model files means no ready frame: the build must fail, not no-op."""
    result = subprocess.run(
        [
            sys.executable,
            str(SCRIBE_DIR / "worker.py"),
            "--models-dir", str(tmp_path / "no-models-here"),
            "--device", "cpu",
            "--cache-dir", str(tmp_path),
        ],
        input=b"",
        capture_output=True,
        timeout=300,
    )
    assert result.returncode != 0
    assert b"cannot load engine" in result.stderr


class _FakePopen:
    """Records the orchestrator argv and plays a clean, silent run."""

    seen: dict = {}
    stdout = iter(())
    returncode = 0

    def __init__(self, cmd, **kwargs):
        _FakePopen.seen["cmd"] = cmd

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False

    def wait(self):
        return 0


def test_run_rust_build_passes_worker_threads_to_the_orchestrator(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine.subprocess, "Popen", _FakePopen)
    kwargs = dict(
        book_id="book", chapters=[], models_dir="models", device="cpu",
        work_dir=tmp_path, cache_dir="cache",
    )

    rust_engine.run_rust_build(**kwargs, worker_threads=4)
    cmd = _FakePopen.seen["cmd"]
    assert cmd[cmd.index("--worker-threads") + 1] == "4"


def test_run_rust_build_omits_worker_threads_at_the_default_of_1(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """A default build sends the pre-RP2 command line, so old orchestrator binaries still start."""
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine.subprocess, "Popen", _FakePopen)
    rust_engine.run_rust_build(
        book_id="book", chapters=[], models_dir="models", device="cpu",
        work_dir=tmp_path, cache_dir="cache",
    )
    assert "--worker-threads" not in _FakePopen.seen["cmd"]


@pytest.mark.parametrize("threads", ["0", "9"])
def test_cli_rejects_worker_threads_outside_1_to_8(tmp_path: Path, threads: str) -> None:
    book = tmp_path / "book.txt"
    book.write_text("x", encoding="utf-8")
    result = CliRunner().invoke(
        cli.app, ["build", str(book), "--engine", "rust", "--worker-threads", threads]
    )
    assert result.exit_code == 1
    assert "--worker-threads must be 1..8" in result.output


def _capture_run_build(monkeypatch: pytest.MonkeyPatch) -> dict:
    """Stub run_build so the CLI test sees its kwargs without building a book."""
    import build as build_module

    seen: dict = {}

    def fake_run_build(*args, **kwargs):
        seen.update(kwargs)
        raise build_module.BuildError("stop after capture")

    monkeypatch.setattr(build_module, "run_build", fake_run_build)
    return seen


def test_cli_forwards_worker_threads_to_run_build_for_the_rust_engine(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    seen = _capture_run_build(monkeypatch)
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    book = tmp_path / "book.txt"
    book.write_text("x", encoding="utf-8")
    CliRunner().invoke(
        cli.app,
        ["build", str(book), "--engine", "rust", "--worker-threads", "4", "--no-progress"],
    )
    assert seen["worker_threads"] == 4


def test_cli_ignores_worker_threads_for_the_python_engine(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    seen = _capture_run_build(monkeypatch)
    book = tmp_path / "book.txt"
    book.write_text("x", encoding="utf-8")
    result = CliRunner().invoke(
        cli.app,
        ["build", str(book), "--engine", "python", "--worker-threads", "3", "--no-progress"],
    )
    assert seen["worker_threads"] == 1
    assert "--worker-threads applies to --engine rust only" in result.output


def _record_rust_run(monkeypatch: pytest.MonkeyPatch) -> dict:
    """Stub the orchestrator call so run_build's rust branch records its kwargs."""
    seen: dict = {}
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine, "run_rust_build", lambda **kwargs: seen.update(kwargs))
    return seen


def test_run_build_hands_worker_threads_to_the_rust_orchestrator(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    _needs_ffmpeg()
    seen = _record_rust_run(monkeypatch)
    epub = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    run_build(
        epub, work_root=tmp_path / "work", out_dir=tmp_path / "out", engine=FakeEngine(),
        show_progress=False, orchestration="rust", worker_threads=4,
    )
    assert seen["worker_threads"] == 4


def test_run_build_defaults_worker_threads_to_1_for_the_rust_orchestrator(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    _needs_ffmpeg()
    seen = _record_rust_run(monkeypatch)
    epub = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    run_build(
        epub, work_root=tmp_path / "work", out_dir=tmp_path / "out", engine=FakeEngine(),
        show_progress=False, orchestration="rust",
    )
    assert seen["worker_threads"] == 1


def _orchestrator_exe() -> str:
    return "scribe-orchestrator.exe" if os.name == "nt" else "scribe-orchestrator"


def _touch_binary(root: Path, profile: str, mtime: int) -> Path:
    path = root / "scribe-rs" / "target" / profile / _orchestrator_exe()
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(b"")
    os.utime(path, (mtime, mtime))
    return path


def test_newer_release_beats_older_debug(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("SCRIBE_ORCHESTRATOR", raising=False)
    _touch_binary(tmp_path, "debug", 1_000)
    release = _touch_binary(tmp_path, "release", 2_000)
    assert rust_engine.find_orchestrator_binary(tmp_path) == str(release)


def test_newer_debug_beats_older_release(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("SCRIBE_ORCHESTRATOR", raising=False)
    _touch_binary(tmp_path, "release", 1_000)
    debug = _touch_binary(tmp_path, "debug", 2_000)
    assert rust_engine.find_orchestrator_binary(tmp_path) == str(debug)


def test_env_var_beats_both_built_binaries(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    _touch_binary(tmp_path, "debug", 1_000)
    _touch_binary(tmp_path, "release", 2_000)
    pinned = tmp_path / "pinned-orchestrator"
    pinned.write_bytes(b"")
    monkeypatch.setenv("SCRIBE_ORCHESTRATOR", str(pinned))
    assert rust_engine.find_orchestrator_binary(tmp_path) == str(pinned)


def test_falls_back_to_path_when_nothing_is_built(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("SCRIBE_ORCHESTRATOR", raising=False)
    monkeypatch.setattr(rust_engine.shutil, "which", lambda name: f"/on/path/{name}")
    assert rust_engine.find_orchestrator_binary(tmp_path) == "/on/path/scribe-orchestrator"


# VRAM-sized layout (DE1, #38)


@pytest.mark.parametrize(
    "free_mb, expected",
    [
        (None, None),
        (3000, None),
        (5700, (1, 4)),
        (5921, (2, 4)),
        (6141, (2, 4)),
        (11000, (3, 4)),
        (24000, (4, 4)),
    ],
)
def test_plan_rust_layout_sizes_workers_to_free_vram(
    free_mb: int | None, expected: tuple[int, int] | None
) -> None:
    assert rust_engine.plan_rust_layout(free_mb) == expected


def test_fit_workers_caps_an_oversized_request_with_a_vram_warning() -> None:
    workers, warning = rust_engine.fit_workers(8, 6141)
    assert workers == 2
    assert warning is not None and "VRAM" in warning


def test_fit_workers_keeps_a_request_that_fits() -> None:
    assert rust_engine.fit_workers(2, 6141) == (2, None)


def test_fit_workers_trusts_the_request_when_vram_is_unknown() -> None:
    assert rust_engine.fit_workers(3, None) == (3, None)


def _fake_smi(monkeypatch: pytest.MonkeyPatch, *, result=None, raises=None) -> None:
    def fake_run(*args, **kwargs):
        if raises is not None:
            raise raises
        return result

    monkeypatch.setattr(rust_engine.subprocess, "run", fake_run)


def test_free_vram_mb_reads_the_first_gpu(monkeypatch: pytest.MonkeyPatch) -> None:
    _fake_smi(monkeypatch, result=subprocess.CompletedProcess([], 0, stdout="5921\n2000\n"))
    assert rust_engine.free_vram_mb() == 5921


@pytest.mark.parametrize(
    "result, raises",
    [
        (None, FileNotFoundError("nvidia-smi")),
        (None, subprocess.TimeoutExpired("nvidia-smi", 10)),
        (subprocess.CompletedProcess([], 0, stdout="No devices were found\n"), None),
        (subprocess.CompletedProcess([], 9, stdout=""), None),
    ],
)
def test_free_vram_mb_is_none_when_nvidia_smi_fails(
    monkeypatch: pytest.MonkeyPatch, result, raises
) -> None:
    _fake_smi(monkeypatch, result=result, raises=raises)
    assert rust_engine.free_vram_mb() is None
