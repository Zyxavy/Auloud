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

import hashlib
import io
import json
import os
import subprocess
import sys
import threading
from pathlib import Path

import pytest

import cli
import rust_engine
from bundle.writer import VOICE_PITCH
from manifest import write_manifest
from progress import JsonlProgressWriter
from tts.cache import get_or_synth
from typer.testing import CliRunner
from build import BuildError, BuildStoppedError, run_build, workers_for_speed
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
            "--models-dir",
            str(tmp_path / "no-models-here"),
            "--device",
            "cpu",
            "--cache-dir",
            str(tmp_path),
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

    def poll(self):
        return self.returncode

    def wait(self):
        return 0


def test_run_rust_build_passes_worker_threads_to_the_orchestrator(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine.subprocess, "Popen", _FakePopen)
    kwargs = dict(
        book_id="book",
        chapters=[],
        models_dir="models",
        device="cpu",
        work_dir=tmp_path,
        cache_dir="cache",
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
        book_id="book",
        chapters=[],
        models_dir="models",
        device="cpu",
        work_dir=tmp_path,
        cache_dir="cache",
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
    assert seen["engine_auto"] is False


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
        epub,
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        engine=FakeEngine(),
        show_progress=False,
        orchestration="rust",
        worker_threads=4,
    )
    assert seen["worker_threads"] == 4


def test_run_build_defaults_worker_threads_to_1_for_the_rust_orchestrator(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    _needs_ffmpeg()
    seen = _record_rust_run(monkeypatch)
    epub = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    run_build(
        epub,
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        engine=FakeEngine(),
        show_progress=False,
        orchestration="rust",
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


@pytest.mark.real_orchestrator
@pytest.mark.parametrize("debug_time", [1_000, 3_000])
def test_source_prefers_release_over_debug(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, debug_time: int
) -> None:
    monkeypatch.delenv("SCRIBE_ORCHESTRATOR", raising=False)
    _touch_binary(tmp_path, "debug", debug_time)
    release = _touch_binary(tmp_path, "release", 2_000)
    assert rust_engine.find_orchestrator_binary(tmp_path) == str(release)


@pytest.mark.real_orchestrator
def test_source_can_use_debug_alone(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv("SCRIBE_ORCHESTRATOR", raising=False)
    debug = _touch_binary(tmp_path, "debug", 2_000)
    assert rust_engine.find_orchestrator_binary(tmp_path) == str(debug)


@pytest.mark.real_orchestrator
@pytest.mark.parametrize(
    "damage", [None, "binary", "digest", "profile", "version", "manifest", "json"]
)
def test_installed_helper_only_uses_its_verified_release(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, damage: str | None
) -> None:
    helper = tmp_path / "Auloud Scribe" / "helper"
    python = helper / "python" / "python.exe"
    python.parent.mkdir(parents=True)
    monkeypatch.setattr(sys, "executable", str(python))
    monkeypatch.chdir(tmp_path)
    other = _touch_binary(tmp_path, "debug", 1_000)
    monkeypatch.setenv("SCRIBE_ORCHESTRATOR", str(other))
    monkeypatch.setenv("PATH", str(other.parent))
    binary = helper / "scribe-orchestrator.exe"
    if damage != "binary":
        binary.write_bytes(b"corrupt" if damage == "digest" else b"release")
    manifest = {
        "scribe": {"version": "1.2.3"},
        "orchestrator": {
            "profile": "debug" if damage == "profile" else "release",
            "version": "0.0.1" if damage == "version" else "1.2.3",
            "sha256": hashlib.sha256(b"release").hexdigest(),
        },
    }
    if damage != "manifest":
        (helper / "helper-manifest.json").write_text(
            "{" if damage == "json" else json.dumps(manifest), encoding="utf-8"
        )
    assert rust_engine.find_orchestrator_binary() == (None if damage else str(binary))


@pytest.mark.real_orchestrator
def test_env_var_beats_both_built_binaries(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    _touch_binary(tmp_path, "debug", 1_000)
    _touch_binary(tmp_path, "release", 2_000)
    pinned = tmp_path / "pinned-orchestrator"
    pinned.write_bytes(b"")
    monkeypatch.setenv("SCRIBE_ORCHESTRATOR", str(pinned))
    assert rust_engine.find_orchestrator_binary(tmp_path) == str(pinned)


@pytest.mark.real_orchestrator
def test_falls_back_to_path_when_nothing_is_built(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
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


@pytest.mark.real_orchestrator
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
@pytest.mark.real_orchestrator
def test_free_vram_mb_is_none_when_nvidia_smi_fails(
    monkeypatch: pytest.MonkeyPatch, result, raises
) -> None:
    _fake_smi(monkeypatch, result=result, raises=raises)
    assert rust_engine.free_vram_mb() is None


class _FakeOrchestrator:
    """Stands in for the orchestrator Popen: scripted stdout, optionally one that never ends.

    terminate() and kill() end the stream, as the real pipe does once the process is gone.
    """

    def __init__(self, lines=(), hang: bool = False) -> None:
        self._lines = list(lines)
        self._hang = hang
        self._ended = threading.Event()
        self.returncode = 0
        self.terminated = False
        self.killed = False
        self._exited = False
        self.stdout = self._stream()

    def _stream(self):
        yield from self._lines
        if self._hang:
            self._ended.wait(10)  # bounded so a broken stop cannot hang the suite

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False

    def terminate(self) -> None:
        self.terminated = True
        self.returncode = 1
        self._exited = True
        self._ended.set()

    def kill(self) -> None:
        self.killed = True
        self.returncode = 1
        self._exited = True
        self._ended.set()

    def poll(self):
        return self.returncode if self._exited else None

    def wait(self, timeout=None):
        self._exited = True
        return self.returncode


@pytest.mark.parametrize(
    "signals, error",
    [
        ([220, 201], None),
        ([201], "omitted ready chapters"),
        ([201, 201], "unexpected ready chapter"),
        ([221], "unexpected ready chapter"),
        ([201.0], "unexpected ready chapter"),
    ],
)
def test_ready_chapters_are_acknowledged_only_after_admission(
    tmp_path, monkeypatch, signals, error
):
    fake = _FakeOrchestrator(
        json.dumps({"type": "chapter_ready", "chapter": index}).encode() for index in signals
    )
    fake.stdin = io.BytesIO()
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")

    def launch(cmd, **kwargs):
        assert "--chapter-ready" in cmd
        assert kwargs["stdin"] == subprocess.PIPE
        return fake

    monkeypatch.setattr(rust_engine.subprocess, "Popen", launch)
    admitted = []

    def accept(index):
        assert fake.stdin.getvalue() == b"ok\n" * len(admitted)
        admitted.append(index)

    def run():
        rust_engine.run_rust_build(
            book_id="book",
            chapters=[{"index": 201}, {"index": 220}],
            models_dir="models",
            device="cpu",
            work_dir=tmp_path,
            cache_dir="cache",
            chapter_ready=accept,
        )

    if error:
        with pytest.raises(RuntimeError, match=error):
            run()
        assert admitted == ([201] if type(signals[0]) is int and signals[0] == 201 else [])
    else:
        run()
        assert admitted == signals
    assert fake.stdin.getvalue() == b"ok\n" * len(admitted)


def test_silent_worker_allows_completion_and_cancellation(tmp_path, monkeypatch):
    fake = _FakeOrchestrator(hang=True)
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine.subprocess, "Popen", lambda cmd, **kwargs: fake)
    monkeypatch.setattr(rust_engine, "STOP_POLL_S", 0.01)
    completed = threading.Event()
    with pytest.raises(BuildStoppedError):
        rust_engine.run_rust_build(
            book_id="book",
            chapters=[],
            models_dir="models",
            device="cpu",
            work_dir=tmp_path,
            cache_dir="cache",
            on_idle=completed.set,
            stopped_fn=completed.is_set,
        )
    assert completed.is_set() and fake.terminated


def test_orchestrator_progress_reaches_events_jsonl_as_synth_progress(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """state lines are not progress, and the JSONL records carry no null fields."""
    fake = _FakeOrchestrator(
        [
            b'{"type":"state","state":"running"}\n',
            b'{"type":"progress","done":2,"total":4,"rtf":0.5,"eta_s":1.5,"cache_hit_rate":0.0}\n',
            b'{"type":"progress","done":4,"total":4,"rtf":0.6,"eta_s":0.0,"cache_hit_rate":0.5}\n',
            b'{"type":"state","state":"done"}\n',
        ]
    )
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine.subprocess, "Popen", lambda cmd, **kwargs: fake)
    events = tmp_path / "events.jsonl"
    with JsonlProgressWriter(events) as writer:
        rust_engine.run_rust_build(
            book_id="book",
            chapters=[],
            models_dir="models",
            device="cpu",
            work_dir=tmp_path,
            cache_dir="cache",
            progress_listener=writer,
        )
    records = [json.loads(line) for line in events.read_text(encoding="utf-8").splitlines()]
    assert records == [
        {"event": "synth_progress", "done": 2, "total": 4, "rtf": 0.5, "eta_s": 1.5},
        {"event": "synth_progress", "done": 4, "total": 4, "rtf": 0.6, "eta_s": 0.0},
    ]


def test_stop_terminates_a_silent_orchestrator_and_raises_build_stopped(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """The orchestrator prints nothing; the stop flag still ends the run within a few seconds."""
    fake = _FakeOrchestrator(hang=True)
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine.subprocess, "Popen", lambda cmd, **kwargs: fake)
    stop = threading.Event()
    threading.Timer(0.2, stop.set).start()
    with pytest.raises(BuildStoppedError, match="stopped"):
        rust_engine.run_rust_build(
            book_id="book",
            chapters=[],
            models_dir="models",
            device="cpu",
            work_dir=tmp_path,
            cache_dir="cache",
            stopped_fn=stop.is_set,
        )
    assert fake.terminated and not fake.killed


def test_rendered_sentences_counts_fills_not_cache_hits(tmp_path: Path) -> None:
    results = {
        "book_id": "book",
        "chapters": [
            {
                "index": 1,
                "title": "One",
                "results": [
                    {"index": 0, "cache_key": "a", "cache_hit": False},
                    {"index": 1, "cache_key": "b", "cache_hit": True},
                ],
            },
            {
                "index": 2,
                "title": "Two",
                "results": [
                    {"index": 0, "cache_key": "c", "cache_hit": False},
                ],
            },
        ],
    }
    path = tmp_path / "build_results.json"
    path.write_text(json.dumps(results), encoding="utf-8")
    assert rust_engine.rendered_sentences(path) == 2
    assert rust_engine.rendered_sentences(tmp_path / "absent.json") == 0


def test_run_build_hands_its_stop_check_to_the_rust_orchestrator(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    _needs_ffmpeg()
    seen = _record_rust_run(monkeypatch)
    epub = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    run_build(
        epub,
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        engine=FakeEngine(),
        show_progress=False,
        orchestration="rust",
    )
    assert callable(seen["stopped_fn"]) and seen["stopped_fn"]() is False


def test_rust_stop_ends_the_build_as_stopped_not_as_a_failure(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """A stop must surface as BuildStoppedError, never wrapped as 'rust orchestration failed'."""
    _needs_ffmpeg()
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")

    def stopped(**kwargs):
        raise BuildStoppedError("build: stopped: rust orchestrator terminated")

    monkeypatch.setattr(rust_engine, "run_rust_build", stopped)
    epub = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    with pytest.raises(BuildStoppedError, match="stopped"):
        run_build(
            epub,
            work_root=tmp_path / "work",
            out_dir=tmp_path / "out",
            engine=FakeEngine(),
            show_progress=False,
            orchestration="rust",
        )
    assert not list((tmp_path / "out").rglob("manifest.json"))


def test_rust_fills_count_only_in_the_build_that_rendered_them(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """The render loop sees the orchestrator's fills as cache hits; the result must say rendered."""
    _needs_ffmpeg()
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    sentences_total = []

    def fake_orchestrator(**kwargs):
        # Stand in for the workers: fill the cache, then report every sentence as synthesized.
        engine = FakeEngine()
        chapters = []
        for chapter in kwargs["chapters"]:
            items = []
            for sentence in chapter["sentences"]:
                get_or_synth(
                    engine,
                    sentence["text"],
                    sentence["voice"],
                    sentence["speed"],
                    VOICE_PITCH,
                    kwargs["cache_dir"],
                )
                items.append({"index": sentence["sid"], "cache_key": "k", "cache_hit": False})
            sentences_total.append(len(items))
            chapters.append(
                {"index": chapter["index"], "title": chapter["title"], "results": items}
            )
        out = Path(kwargs["work_dir"]) / "build_results.json"
        out.write_text(
            json.dumps({"book_id": kwargs["book_id"], "chapters": chapters}), encoding="utf-8"
        )

    monkeypatch.setattr(rust_engine, "run_rust_build", fake_orchestrator)
    epub = _make_epub(tmp_path / "book.epub", ["Chapter One", "Chapter Two", "Chapter Three"])
    result = run_build(
        epub,
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        engine=FakeEngine(),
        show_progress=False,
        orchestration="rust",
    )
    assert sentences_total and result.cache_misses == sum(sentences_total)
    assert result.cache_hits == result.total_sentences - sum(sentences_total)
    assert sum(sentences_total) < result.total_sentences

    _rust_fails(monkeypatch, RuntimeError("worker failed before writing results"))
    events = []
    retry = run_build(
        epub,
        work_root=tmp_path / "work",
        out_dir=tmp_path / "retry",
        engine=FakeEngine(),
        show_progress=False,
        orchestration="rust",
        engine_auto=True,
        chapters="2",
        force_chapters="2",
        progress_listener=events.append,
    )
    assert retry.rendered == 1
    assert (retry.cache_hits, retry.cache_misses) == (retry.total_sentences, 0)
    assert (events[-1]["cached"], events[-1]["rendered"]) == (retry.total_sentences, 0)


# DE3: --engine auto is the default; explicit flags win (resolve_engine is pure)


def _resolve(
    requested: str = "auto",
    *,
    device: str = "cuda",
    binary: str | None = "scribe-orchestrator",
    free_mb: int | None = 6141,
    workers: int | None = None,
    threads: int | None = None,
    render_speed: str = "balanced",
    tier_workers: int = 4,
) -> tuple[str, int, int, str]:
    return rust_engine.resolve_engine(
        requested,
        device,
        binary,
        free_mb,
        workers,
        threads,
        render_speed=render_speed,
        tier_workers=tier_workers,
    )


def test_auto_picks_rust_with_the_vram_layout() -> None:
    engine, workers, threads, note = _resolve()
    assert (engine, workers, threads) == ("rust", 2, 4)
    assert "free VRAM" in note


def test_auto_without_a_binary_picks_python_at_the_render_speed_tier() -> None:
    engine, workers, threads, note = _resolve(binary=None)
    assert (engine, workers, threads) == ("python", 4, 1)
    assert "no orchestrator binary" in note


def test_auto_on_cpu_picks_python() -> None:
    assert _resolve(device="cpu")[0] == "python"


def test_auto_with_too_little_free_vram_picks_python() -> None:
    assert _resolve(free_mb=3000)[0] == "python"


def test_auto_with_unknown_vram_picks_python_and_never_forces_one_worker() -> None:
    assert _resolve(free_mb=None)[0] == "python"


def test_auto_slow_keeps_the_serial_python_render() -> None:
    engine, workers, threads, _ = _resolve(render_speed="slow", tier_workers=1)
    assert (engine, workers, threads) == ("python", 1, 1)


def test_explicit_rust_with_unknown_vram_runs_one_worker_of_four_threads() -> None:
    assert _resolve("rust", free_mb=None)[:3] == ("rust", 1, 4)


def test_explicit_rust_caps_an_oversized_workers_request_with_a_vram_warning() -> None:
    engine, workers, _, note = _resolve("rust", workers=8)
    assert (engine, workers) == ("rust", 2)
    assert "VRAM" in note


def test_explicit_python_ignores_vram() -> None:
    engine, workers, _, _ = _resolve("python", free_mb=6141, workers=3)
    assert (engine, workers) == ("python", 3)


def test_explicit_workers_and_threads_win_under_auto() -> None:
    assert _resolve(workers=1, threads=3)[:3] == ("rust", 1, 3)


def test_hermetic_by_default_the_suite_never_finds_the_orchestrator_or_a_gpu() -> None:
    assert rust_engine.find_orchestrator_binary() is None
    assert rust_engine.free_vram_mb() is None


def test_cli_default_engine_is_auto_and_says_which_it_chose(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    seen = _capture_run_build(monkeypatch)
    book = tmp_path / "book.txt"
    book.write_text("x", encoding="utf-8")
    result = CliRunner().invoke(cli.app, ["build", str(book), "--no-progress"])
    assert seen["orchestration"] == "python"
    assert "engine: python balanced (no orchestrator binary)" in result.output


def test_cli_auto_uses_rust_when_the_gpu_has_room(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr("device.resolve_device_providers", lambda _: ["CUDAExecutionProvider"])
    seen = _capture_run_build(monkeypatch)
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine, "free_vram_mb", lambda: 6141)
    book = tmp_path / "book.txt"
    book.write_text("x", encoding="utf-8")
    result = CliRunner().invoke(cli.app, ["build", str(book), "--no-progress"])
    assert (seen["orchestration"], seen["rust_workers"], seen["worker_threads"]) == ("rust", 2, 4)
    assert seen["engine_auto"] is True
    assert "engine: rust 2 workers x 4 threads" in result.output


def test_cli_auto_with_slow_render_speed_stays_on_python(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    seen = _capture_run_build(monkeypatch)
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine, "free_vram_mb", lambda: 6141)
    book = tmp_path / "book.txt"
    book.write_text("x", encoding="utf-8")
    CliRunner().invoke(cli.app, ["build", str(book), "--no-progress", "--render-speed", "slow"])
    assert (seen["orchestration"], seen["workers"]) == ("python", 1)


@pytest.mark.parametrize(
    "flags",
    [["--device", "cpu"], ["--render-speed", "slow"], ["--engine", "python"]],
)
def test_cli_skips_the_vram_probe_when_rust_is_ruled_out(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, flags: list[str]
) -> None:
    seen = _capture_run_build(monkeypatch)
    probed: list[int] = []
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine, "free_vram_mb", lambda: probed.append(1) or 6141)
    book = tmp_path / "book.txt"
    book.write_text("x", encoding="utf-8")
    CliRunner().invoke(cli.app, ["build", str(book), "--no-progress", *flags])
    assert probed == []
    assert seen["orchestration"] == "python"


def test_cli_explicit_rust_still_probes_vram_on_cpu_device(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    seen = _capture_run_build(monkeypatch)
    probed: list[int] = []
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine, "free_vram_mb", lambda: probed.append(1) or 6141)
    book = tmp_path / "book.txt"
    book.write_text("x", encoding="utf-8")
    CliRunner().invoke(
        cli.app, ["build", str(book), "--no-progress", "--engine", "rust", "--device", "cpu"]
    )
    assert probed == [1]
    assert seen["orchestration"] == "rust"


# DEF: final-review fixes (auto fallback, stream robustness, auto layout cap, tier workers)


def test_progress_without_fields_is_skipped_not_a_key_error(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    fake = _FakeOrchestrator(
        [
            b'{"type":"progress"}\n',
            b'{"type":"progress","done":1,"total":2,"rtf":0.5,"eta_s":1.0}\n',
        ]
    )
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine.subprocess, "Popen", lambda cmd, **kwargs: fake)
    seen: list[dict] = []
    rust_engine.run_rust_build(
        book_id="book",
        chapters=[],
        models_dir="models",
        device="cpu",
        work_dir=tmp_path,
        cache_dir="cache",
        progress_listener=seen.append,
    )
    assert [event["done"] for event in seen] == [1]


def test_a_failing_progress_listener_terminates_the_orchestrator(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    fake = _FakeOrchestrator(
        [b'{"type":"progress","done":1,"total":2,"rtf":0.5,"eta_s":1.0}\n'], hang=True
    )
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine.subprocess, "Popen", lambda cmd, **kwargs: fake)

    def broken(event: dict) -> None:
        raise ValueError("listener broke")

    with pytest.raises(ValueError, match="listener broke"):
        rust_engine.run_rust_build(
            book_id="book",
            chapters=[],
            models_dir="models",
            device="cpu",
            work_dir=tmp_path,
            cache_dir="cache",
            progress_listener=broken,
        )
    assert fake.terminated


def test_a_stopped_build_never_spawns_the_orchestrator_or_writes_the_manifest(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    spawned: list = []
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine.subprocess, "Popen", lambda cmd, **kwargs: spawned.append(cmd))
    with pytest.raises(BuildStoppedError):
        rust_engine.run_rust_build(
            book_id="book",
            chapters=[],
            models_dir="models",
            device="cpu",
            work_dir=tmp_path,
            cache_dir="cache",
            stopped_fn=lambda: True,
        )
    assert spawned == []
    assert not (tmp_path / "build_manifest.json").exists()


@pytest.mark.parametrize(
    "free_mb, expected",
    [(5700, None), (5921, (2, 4)), (11000, (2, 4)), (24000, (2, 4))],
)
def test_auto_layout_caps_at_two_workers_and_needs_two_to_fit(
    free_mb: int, expected: tuple[int, int] | None
) -> None:
    assert rust_engine.plan_rust_layout(free_mb, max_workers=2, min_workers=2) == expected


def test_auto_caps_rust_at_two_workers_on_a_big_card() -> None:
    assert _resolve(free_mb=11000)[:3] == ("rust", 2, 4)


def test_auto_with_room_for_one_worker_only_picks_python() -> None:
    engine, _, _, note = _resolve(free_mb=5700)
    assert engine == "python"
    assert "two workers" in note


def test_cli_render_speed_is_case_insensitive_so_slow_stays_python(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    seen = _capture_run_build(monkeypatch)
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine, "free_vram_mb", lambda: 6141)
    book = tmp_path / "book.txt"
    book.write_text("x", encoding="utf-8")
    result = CliRunner().invoke(
        cli.app, ["build", str(book), "--no-progress", "--render-speed", "Slow"]
    )
    assert seen["orchestration"] == "python"
    assert "engine: python slow" in result.output


def test_cli_auto_rust_keeps_the_render_tier_for_the_python_stage(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr("device.resolve_device_providers", lambda _: ["CUDAExecutionProvider"])
    seen = _capture_run_build(monkeypatch)
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")
    monkeypatch.setattr(rust_engine, "free_vram_mb", lambda: 6141)
    book = tmp_path / "book.txt"
    book.write_text("x", encoding="utf-8")
    CliRunner().invoke(cli.app, ["build", str(book), "--no-progress", "--render-speed", "fast"])
    assert (seen["rust_workers"], seen["workers"]) == (2, workers_for_speed("fast"))


def test_run_build_sends_rust_workers_to_the_orchestrator_not_the_chapter_threads(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    _needs_ffmpeg()
    seen = _record_rust_run(monkeypatch)
    epub = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    run_build(
        epub,
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        engine=FakeEngine(),
        show_progress=False,
        orchestration="rust",
        workers=3,
        rust_workers=2,
    )
    assert seen["workers"] == 2


def _rust_fails(monkeypatch: pytest.MonkeyPatch, exc: Exception) -> None:
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scribe-orchestrator")

    def boom(**kwargs):
        raise exc

    monkeypatch.setattr(rust_engine, "run_rust_build", boom)


@pytest.mark.parametrize(
    "providers,free_mb,binary,reason",
    [
        (["CPUExecutionProvider"], 6141, "release", "device cpu"),
        (["CUDAExecutionProvider"], 5700, "release", "too little free VRAM"),
        (["CUDAExecutionProvider"], 6141, None, "no orchestrator binary"),
        (["CUDAExecutionProvider"], 6141, "release", "Rust engine failed: launch failed"),
    ],
)
def test_desktop_backend_tracks_actual_render(
    tmp_path, monkeypatch, providers, free_mb, binary, reason
):
    _needs_ffmpeg()
    _rust_fails(monkeypatch, OSError("launch failed"))
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: binary)
    monkeypatch.setattr(rust_engine, "free_vram_mb", lambda: free_mb)
    monkeypatch.setattr("device.resolve_device_providers", lambda _: providers)
    monkeypatch.setattr("build.create_engine", lambda *a, **kw: FakeEngine())
    epub = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    status = tmp_path / "backend.json"
    events = tmp_path / "events.jsonl"
    result = CliRunner().invoke(
        cli.app,
        [
            "build",
            str(epub),
            "--work-dir",
            str(tmp_path / "work"),
            "--out-dir",
            str(tmp_path / "out"),
            "--no-progress",
            "--backend-json",
            str(status),
            "--events-jsonl",
            str(events),
        ],
    )
    assert result.exit_code == 0, result.output
    backend = json.loads(status.read_bytes())
    assert backend["engine"] == "python"
    assert (backend["workers"], backend["threads"]) == (workers_for_speed("balanced"), 1)
    assert reason in backend["reason"]
    done = json.loads(events.read_bytes().splitlines()[-1])
    assert done["event"] == "build_done"
    assert done["rendered"] + done["cached"] == 26


def test_auto_falls_back_to_python_when_rust_fails(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    _needs_ffmpeg()
    _rust_fails(monkeypatch, RuntimeError("orchestrator failed (exit 1)"))
    epub = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    result = run_build(
        epub,
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        engine=FakeEngine(),
        show_progress=False,
        orchestration="rust",
        engine_auto=True,
    )
    line = "rust engine failed: orchestrator failed (exit 1); continuing with the Python engine"
    assert result.rendered == 1 and result.failed == []
    assert list((tmp_path / "out").rglob("manifest.json"))
    assert line in next((tmp_path / "work").rglob("scribe.log")).read_text(encoding="utf-8")
    assert line in capsys.readouterr().err


def test_explicit_rust_failure_still_raises_build_error(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    _needs_ffmpeg()
    _rust_fails(monkeypatch, RuntimeError("orchestrator failed (exit 1)"))
    epub = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    with pytest.raises(BuildError, match="rust orchestration failed: orchestrator failed"):
        run_build(
            epub,
            work_root=tmp_path / "work",
            out_dir=tmp_path / "out",
            engine=FakeEngine(),
            show_progress=False,
            orchestration="rust",
        )


def test_auto_does_not_fall_back_when_the_build_is_stopped(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    _needs_ffmpeg()
    _rust_fails(monkeypatch, BuildStoppedError("build: stopped: rust orchestrator terminated"))
    epub = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    with pytest.raises(BuildStoppedError, match="stopped"):
        run_build(
            epub,
            work_root=tmp_path / "work",
            out_dir=tmp_path / "out",
            engine=FakeEngine(),
            show_progress=False,
            orchestration="rust",
            engine_auto=True,
        )
    assert not list((tmp_path / "out").rglob("manifest.json"))
