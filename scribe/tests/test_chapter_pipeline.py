# SPDX-License-Identifier: AGPL-3.0-or-later

"""Acceptance checks for the incremental Rust-to-Python chapter handoff."""

from __future__ import annotations

import hashlib
import json
import time
from pathlib import Path

import pytest

import build as build_module
import rust_engine
from build import BuildStoppedError, run_build
from bundle.validate import validate_bundle
from bundle.writer import VOICE_PITCH
from draft import book_id_for_file, book_id_for_range
from test_build import FakeEngine, _make_epub, _needs_ffmpeg
from tts.cache import get_or_synth


@pytest.fixture(autouse=True)
def overlap(monkeypatch):
    monkeypatch.delenv("SCRIBE_PIPELINE", raising=False)


def _ready(kwargs, chapter):
    engine = FakeEngine()
    for sentence in chapter["sentences"]:
        get_or_synth(
            engine,
            sentence["text"],
            sentence["voice"],
            sentence["speed"],
            VOICE_PITCH,
            kwargs["cache_dir"],
        )
    kwargs["chapter_ready"](chapter["index"])


def _wait_for_validation(kwargs, events, index):
    deadline = time.monotonic() + 60
    while not any(e.get("event") == "chapter_done" and e["chapter"] == index for e in events):
        assert time.monotonic() < deadline, f"chapter {index} did not finish during synthesis"
        kwargs["on_idle"]()
        time.sleep(0.01)


def _bundle_hashes(path: Path) -> dict[str, str]:
    return {
        p.relative_to(path).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
        for p in path.rglob("*")
        if p.is_file()
    }


def _install_rust(monkeypatch: pytest.MonkeyPatch, run) -> None:
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: "scripted")
    monkeypatch.setattr(rust_engine, "run_rust_build", run)


def test_range_validates_private_chapters_before_late_ready_and_publishes_ordered(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", [f"Chapter {n}" for n in range(1, 221)])
    work = tmp_path / "work"
    out = tmp_path / "out"
    initial = run_build(
        source, work_root=work, out_dir=out, engine=FakeEngine(), chapters="1", show_progress=False
    )
    old_export = _bundle_hashes(out)

    events = []

    def run(**kwargs):
        first, second, *later = kwargs["chapters"]
        _ready(kwargs, second)
        _ready(kwargs, first)
        _wait_for_validation(kwargs, events, 201)
        work_dir = initial.work_dir
        private = work_dir / "render" / "text" / "ch201.json"
        audio = work_dir / "render" / "audio" / "ch201.mp3"
        data = json.loads(private.read_bytes())
        script = json.loads((work_dir / "script.json").read_bytes())
        assert (
            build_module.chapter_up_to_date(
                build_module.ChapterFile.from_dict(script["chapters"][200]),
                private,
                audio,
                data[build_module.RENDER_FINGERPRINT_KEY],
            )
            is not None
        )
        assert _bundle_hashes(out) == old_export
        for chapter in later:
            _ready(kwargs, chapter)

    _install_rust(monkeypatch, run)
    result = run_build(
        source,
        work_root=work,
        out_dir=out,
        engine=FakeEngine(),
        chapters="201-220",
        orchestration="rust",
        show_progress=False,
        progress_listener=events.append,
    )
    assert sorted(e["chapter"] for e in events if e.get("event") == "chapter_done") == list(
        range(201, 221)
    )
    assert result.rendered == 20
    assert validate_bundle(out).ok
    manifest = json.loads((out / "manifest.json").read_text(encoding="utf-8"))
    assert [c["source_index"] for c in manifest["chapters"]] == list(range(201, 221))
    assert [c["index"] for c in manifest["chapters"]] == list(range(1, 21))
    _, source_sha = book_id_for_file(source)
    assert manifest["id"] == book_id_for_range(source_sha, list(range(201, 221)))


def test_interrupted_range_reuses_validated_work_on_resume(tmp_path, monkeypatch):
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["One.", "Two.", "Three."])
    out = tmp_path / "out"
    options = dict(
        work_root=tmp_path / "work", out_dir=out, engine=FakeEngine(), show_progress=False
    )
    run_build(source, chapters="1", **options)
    old_export = _bundle_hashes(out)
    events = []

    def stop(**kwargs):
        _ready(kwargs, kwargs["chapters"][0])
        _wait_for_validation(kwargs, events, 2)
        raise BuildStoppedError("scripted interruption")

    _install_rust(monkeypatch, stop)
    with pytest.raises(BuildStoppedError, match="scripted interruption"):
        run_build(
            source, chapters="2-3", orchestration="rust", progress_listener=events.append, **options
        )
    assert _bundle_hashes(out) == old_export

    def resume(**kwargs):
        assert [c["index"] for c in kwargs["chapters"]] == [3]
        _ready(kwargs, kwargs["chapters"][0])

    _install_rust(monkeypatch, resume)
    result = run_build(source, chapters="2-3", orchestration="rust", **options)
    assert result.skipped == result.rendered == 1
    assert validate_bundle(out).ok
    _install_rust(monkeypatch, lambda **kw: pytest.fail("cached chapter"))
    cached = run_build(source, chapters="2", orchestration="rust", **options)
    assert cached.skipped == 1 and cached.rendered == 0


def test_auto_fallback_assembles_cache_filled_before_rust_failure(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["One.", "Two."])
    out = tmp_path / "out"

    def partial_failure(**kwargs):
        _ready(kwargs, kwargs["chapters"][0])
        raise RuntimeError("worker lost after partial range cache fill")

    _install_rust(monkeypatch, partial_failure)
    events: list[dict] = []
    result = run_build(
        source,
        work_root=tmp_path / "work",
        out_dir=out,
        engine=FakeEngine(),
        chapters="1-2",
        orchestration="rust",
        engine_auto=True,
        show_progress=False,
        progress_listener=events.append,
    )
    assert result.rendered == 2 and result.failed == []
    assert sorted(e["chapter"] for e in events if e.get("event") == "chapter_done") == [1, 2]
    assert any(e.get("event") == "rust_fallback" for e in events)
    assert validate_bundle(out).ok


def test_packed_resume_reuses_speech_before_pruning(tmp_path, monkeypatch):
    _needs_ffmpeg()
    monkeypatch.setenv("SCRIBE_CACHE_FORMAT", "sqlite16")
    monkeypatch.setenv("SCRIBE_CACHE_MAX_GB", "0")
    source = _make_epub(tmp_path / "book.epub", ["One.", "Two."])
    options = dict(
        work_root=tmp_path / "work", out_dir=tmp_path / "out", chapters="1", show_progress=False
    )
    with pytest.raises(build_module.BuildError, match="simulated failure"):
        run_build(source, engine=FakeEngine(), fail_after=1, **options)

    _install_rust(monkeypatch, lambda **kw: pytest.fail("started a worker for cached speech"))
    warm = run_build(
        source, engine=FakeEngine(), orchestration="rust", force_chapters="1", **options
    )
    assert warm.cache_hits > 0 and warm.cache_misses == 0
    assert validate_bundle(warm.bundle_dir).ok

    cold = run_build(source, engine=FakeEngine(), force_chapters="1", **options)
    assert cold.cache_misses > 0
    assert validate_bundle(cold.bundle_dir).ok


def test_cache_only_reassembly_and_damaged_entry(tmp_path, monkeypatch):
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["One.", "Two."])
    options = dict(
        work_root=tmp_path / "work",
        bundle_root=tmp_path / "bundles",
        engine=FakeEngine(),
        show_progress=False,
    )
    first = run_build(source, **options)
    _install_rust(monkeypatch, lambda **kw: pytest.fail("started a worker for cached speech"))
    warm = run_build(source, orchestration="rust", force_chapters="1-2", **options)
    assert warm.rendered == 2 and warm.cache_misses == 0
    damaged = next((first.work_dir / "cache").glob("*.flac"))
    damaged.write_bytes(b"torn")
    requests = []

    def repair(**kwargs):
        for chapter in kwargs["chapters"]:
            requests.extend(chapter["sentences"])
            _ready(kwargs, chapter)

    _install_rust(monkeypatch, repair)
    repaired = run_build(source, orchestration="rust", force_chapters="1-2", **options)
    assert len(requests) == 1
    assert damaged.read_bytes().startswith(b"fLaC")
    assert validate_bundle(repaired.bundle_dir).ok


def test_split_requests_share_only_identical_effective_inputs(tmp_path):
    from bundle.models import Block, ChapterFile, Sentence
    from text.cast import ResolvedVoice

    engines = {"kokoro": FakeEngine("k"), "piper": FakeEngine("p")}
    part = "word " * 140 + "pause,"
    text = f"{part} {part} End."
    chapter = ChapterFile(
        "1.2", 1, "A", blocks=[Block(1, "para", sentences=[Sentence(1, "a", text)])]
    )
    voice = ResolvedVoice("a", "v", 1.0)
    plan = build_module.SpeechPlan(tmp_path)
    items, owners = plan.requests(chapter, {1: voice}, engines)
    assert [r["text"] for r in items] == [part, "End."]
    assert owners == {1}
    chapter.chapter = 2
    assert plan.requests(chapter, {1: voice}, engines) == ([], {1})
    piper = ResolvedVoice("a", "v", 1.0, engine="piper")
    assert plan.requests(chapter, {1: piper}, engines) == (items, {2})
    engines["kokoro"] = FakeEngine("new model")
    assert plan.requests(chapter, {1: voice}, engines) == (items, {2})


def test_continue_prioritizes_target_despite_out_of_order_rust_completion(tmp_path, monkeypatch):
    from ui.listening import chapters, listen

    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", [f"Chapter {n}" for n in range(1, 6)])
    work = tmp_path / "work" / book_id_for_file(source)[0]
    job = tmp_path / "job"
    out = tmp_path / "out"

    def run(**kwargs):
        target, later, earlier = kwargs["chapters"]
        assert [c["index"] for c in kwargs["chapters"]] == [3, 4, 2]
        _ready(kwargs, later)
        _ready(kwargs, target)
        assert chapters(job, work)[0] == {"chapter": 3, "state": "ready"}
        assert listen(job, work, 3) == (work / "render/audio/ch003.mp3").read_bytes()
        assert not (out / "manifest.json").exists()
        _ready(kwargs, earlier)

    _install_rust(monkeypatch, run)
    run_build(
        source,
        work_root=work.parent,
        out_dir=out,
        engine=FakeEngine(),
        chapters="2-4",
        orchestration="rust",
        mode="continue",
        position=3,
        preview_dir=job,
        show_progress=False,
    )
    assert validate_bundle(out).ok
    manifest = json.loads((out / "manifest.json").read_bytes())
    assert [c["source_index"] for c in manifest["chapters"]] == [2, 3, 4]


def test_rust_manifest_uses_spoken_form_and_export_keeps_source_text(tmp_path, monkeypatch):
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    work = tmp_path / "work" / book_id_for_file(source)[0]
    work.mkdir(parents=True)
    (work / "narration.json").write_text(
        json.dumps(
            {
                "rules": [{"match": "alder", "say": "awl der"}],
            }
        ),
        encoding="utf8",
    )

    def run(**kwargs):
        (chapter,) = kwargs["chapters"]
        inputs = [s["text"] for s in chapter["sentences"]]
        assert any("awl der" in line for line in inputs)
        assert not any("alder" in line for line in inputs)
        _ready(kwargs, chapter)

    _install_rust(monkeypatch, run)
    engine = FakeEngine()
    result = run_build(
        source,
        work_root=work.parent,
        out_dir=tmp_path / "out",
        engine=engine,
        orchestration="rust",
        show_progress=False,
    )
    assert not engine.calls
    text = (result.bundle_dir / "text/ch001.json").read_text(encoding="utf8")
    assert "alder" in text and "awl der" not in text
