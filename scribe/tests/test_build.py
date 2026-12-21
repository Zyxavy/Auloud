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

"""SW9: ``scribe build`` (resume, strict, orphans, log/totals) + ``inspect``.

All rendering uses a fake engine with tiny generated audio (exact 100 ms
sine tones) plus real ffmpeg/ffprobe — no real TTS, no new slow tests.
Encode-dependent tests skip loudly when ffmpeg/ffprobe are missing.
"""

from __future__ import annotations

import hashlib
import json
import os
import shutil
import subprocess
import threading
import time
from pathlib import Path

import numpy as np
import pytest
from ebooklib import epub
from typer.testing import CliRunner

import cli
import build as build_module
from build import (
    CAST_FILENAME,
    BuildError,
    BuildResult,
    BuildStoppedError,
    compare_bundles,
    ensure_script,
    format_summary,
    remove_stale_chapter_files,
    run_build,
    workers_for_speed,
)
from bundle.inspect import InspectError, format_inspect, inspect_bundle
from bundle.models import ChapterFile
from bundle.validate import AudioProbe, AudioProbeError, ChapterProbe, validate_bundle
from bundle.writer import BundleWriteError
from draft import SCRIPT_FILENAME, book_id_for_file, run_draft
from text.cast import read_cast, write_cast
from tts.base import TTSEngine

FIXTURES = Path(__file__).resolve().parents[2] / "spec" / "fixtures"

#: One synthetic sentence (~9 words); 25 repeats clear the 200-word tiny-merge.
SENTENCE = "The quiet alder fox crosses the mossy hill at dawn."
REPEATS = 25
FAIL_MARKER = "The broken bell never rings again."


def _needs_ffmpeg() -> None:
    if shutil.which("ffmpeg") is None or shutil.which("ffprobe") is None:
        pytest.skip("ffmpeg/ffprobe not on PATH (build tests need real binaries)")


class FakeEngine(TTSEngine):
    """Deterministic stand-in: exact 100 ms sine per sentence, records calls."""

    def __init__(self, version: str = "fake-9") -> None:
        self.calls: list[tuple[str, str, float]] = []
        self._version = version

    @property
    def sample_rate(self) -> int:
        return 24_000

    @property
    def engine_version(self) -> str:
        return self._version

    def synth(self, text: str, voice: str, speed: float) -> np.ndarray:
        self.calls.append((text, voice, float(speed)))
        freq = 440.0 + (len(text) % 5) * 110.0  # deterministic across processes
        t = np.arange(2400, dtype=np.float64) / 24_000
        return (0.4 * np.sin(2 * np.pi * freq * t)).astype(np.float32)


class FailingEngine(FakeEngine):
    """Fake engine that blows up on any sentence containing a marker."""

    def __init__(self, marker: str = FAIL_MARKER) -> None:
        super().__init__()
        self.marker = marker

    def synth(self, text: str, voice: str, speed: float) -> np.ndarray:
        if self.marker in text:
            raise RuntimeError(f"synth boom on purpose: {text[:24]}")
        return super().synth(text, voice, speed)


class FlakyEncode:
    """Wraps the real chapter encoder; blows up on one chapter's MP3."""

    def __init__(self, real, marker: str) -> None:
        self.real = real
        self.marker = marker

    def __call__(self, to_encode, mp3_path, chapter_label: str = "", **kwargs) -> None:
        if self.marker in str(mp3_path):
            raise RuntimeError(f"encode boom on purpose: {mp3_path.name}")
        return self.real(to_encode, mp3_path, chapter_label=chapter_label, **kwargs)


def _make_epub(
    path: Path,
    titles: list[str],
    *,
    book_title: str = "Build Test Book",
    marker_chapter: int = 0,
) -> Path:
    """Synthetic EPUB with one long chapter per title (each over 200 words)."""
    book = epub.EpubBook()
    book.set_identifier("test-build-book")
    book.set_title(book_title)
    book.set_language("en")
    book.add_author("Build Author")
    items = []
    for pos, title in enumerate(titles, start=1):
        body = " ".join([SENTENCE] * REPEATS)
        if pos == marker_chapter:
            body += f" {FAIL_MARKER}"
        item = epub.EpubHtml(title=title, file_name=f"ch{pos}.xhtml", lang="en")
        item.content = f"<h1>{title}</h1><p>{body}</p>"
        book.add_item(item)
        items.append(item)
    book.toc = [
        epub.Link(f"ch{pos}.xhtml", title, f"ch{pos}") for pos, title in enumerate(titles, 1)
    ]
    book.add_item(epub.EpubNcx())
    book.add_item(epub.EpubNav())
    book.spine = items
    epub.write_epub(str(path), book)
    return path


def _script_sentences(work_dir: Path, book_id: str) -> list[list[str]]:
    """Sentence texts per chapter from a work folder's script.json."""
    data = json.loads((work_dir / book_id / SCRIPT_FILENAME).read_text(encoding="utf-8"))
    out = []
    for raw in data["chapters"]:
        chapter = ChapterFile.from_dict(raw)
        out.append([s.text for s in chapter.sentences_in_order()])
    return out


def _sha(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def test_build_probes_each_chapter_once_and_explicit_validation_probes_again(tmp_path, monkeypatch):
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["One", "Two"])
    calls = []
    run = subprocess.run

    def record(command, *args, **kwargs):
        if Path(command[0]).stem.lower() == "ffprobe":
            calls.append(Path(command[-1]))
        return run(command, *args, **kwargs)

    monkeypatch.setattr(subprocess, "run", record)
    for skipped in (0, 2):
        calls.clear()
        result = run_build(
            source,
            work_root=tmp_path / "work",
            out_dir=tmp_path / "out",
            engine=FakeEngine(),
            workers=2,
            show_progress=False,
        )
        assert result.skipped == skipped
        assert len(calls) == 2
        calls.clear()
        assert validate_bundle(result.bundle_dir).ok
        assert sorted(path.name for path in calls) == ["ch001.mp3", "ch002.mp3"]


def test_build_rejects_changed_staged_audio_with_same_size_and_mtime(tmp_path, monkeypatch):
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["One"])
    copy = shutil.copyfile

    def corrupt(src, dst, **kwargs):
        result = copy(src, dst, **kwargs)
        path = Path(dst)
        if path.suffix == ".mp3":
            stat = Path(src).stat()
            data = bytearray(path.read_bytes())
            data[-1] ^= 1
            path.write_bytes(data)
            os.utime(path, ns=(stat.st_atime_ns, stat.st_mtime_ns))
        return result

    monkeypatch.setattr(shutil, "copyfile", corrupt)
    with pytest.raises(BundleWriteError, match="does not match the validated chapter"):
        run_build(
            source,
            work_root=tmp_path / "work",
            out_dir=tmp_path / "out",
            engine=FakeEngine(),
            show_progress=False,
        )
    assert not (tmp_path / "out" / "manifest.json").exists()


def test_failed_or_mutating_probe_never_certifies_a_copy(tmp_path, monkeypatch):
    path = tmp_path / "chapter.mp3"
    path.write_bytes(b"first")
    evidence = ChapterProbe()
    good = AudioProbe("mp3", 1, 24000, 64000, True, 1000, True)

    def fail(_path):
        raise AudioProbeError("ffprobe failed")

    def mutate(path):
        path.write_bytes(b"other")
        return good

    for probe in (fail, mutate):
        monkeypatch.setattr("bundle.validate.probe_audio_ffprobe", probe)
        with pytest.raises(AudioProbeError):
            evidence.measure(path)
        with pytest.raises(AudioProbeError):
            evidence.verified_copy(path)
        path.write_bytes(b"first")
    monkeypatch.setattr("bundle.validate.probe_audio_ffprobe", lambda _: good)
    assert evidence.measure(path) == good
    assert evidence.verified_copy(path) == good


# ---------------------------------------------------------------------------
# (a) kill simulation: abort, resume, identical bundle (modulo created_at)
# ---------------------------------------------------------------------------


def test_kill_resume_identical_bundle(tmp_path: Path) -> None:
    """fail_after=1 aborts; rerun resumes (skips + cache reuse) and matches
    an uninterrupted build byte-for-byte except manifest.created_at."""
    _needs_ffmpeg()
    epub_path = _make_epub(tmp_path / "book.epub", ["Chapter One", "Chapter Two", "Chapter Three"])
    work_kill = tmp_path / "work-kill"
    out_kill = tmp_path / "out-kill"
    killer = FakeEngine()
    with pytest.raises(BuildError, match="simulated failure"):
        run_build(
            epub_path,
            work_root=work_kill,
            out_dir=out_kill,
            engine=killer,
            fail_after=1,
            show_progress=False,
        )
    # The killed run rendered chapter 1 only: no bundle, but render artifacts.
    book_id, _ = book_id_for_file(epub_path)
    render1 = work_kill / book_id / "render"
    assert (render1 / "audio" / "ch001.mp3").is_file()
    assert (render1 / "text" / "ch001.json").is_file()
    assert not (render1 / "audio" / "ch002.mp3").exists()
    assert not (out_kill / "manifest.json").exists()
    mp3_before = _sha(render1 / "audio" / "ch001.mp3")
    json_before = _sha(render1 / "text" / "ch001.json")
    script_all = _script_sentences(work_kill, book_id)
    ch1_texts = script_all[0]
    # The kill run synthesized chapter 1's UNIQUE sentences exactly once
    # (the 25 repeated body sentences share one cache entry after the first).
    assert sorted(c[0] for c in killer.calls) == sorted(set(ch1_texts))

    resumer = FakeEngine()
    resumed = run_build(
        epub_path,
        work_root=work_kill,
        out_dir=out_kill,
        engine=resumer,
        show_progress=False,
    )
    assert isinstance(resumed, BuildResult)
    assert (resumed.skipped, resumed.rendered) == (1, 2)
    assert resumed.failed == []
    for name in ("ch001.json", "ch002.json", "ch003.json"):
        private = json.loads((render1 / "text" / name).read_text(encoding="utf-8"))
        exported = json.loads((out_kill / "text" / name).read_text(encoding="utf-8"))
        assert build_module.RENDER_FINGERPRINT_KEY in private
        assert {
            build_module.RENDER_FINGERPRINT_KEY,
            "audio_sha256",
            "fallback_silence_ms",
        }.isdisjoint(exported)

    # Finished chapters untouched: chapter-1 artifacts bit-identical.
    assert _sha(render1 / "audio" / "ch001.mp3") == mp3_before
    assert _sha(render1 / "text" / "ch001.json") == json_before
    # Cache reuse: the resume skipped chapter 1 entirely (no synth calls for
    # its sentences — not even cache lookups), and chapters 2-3 re-hit the
    # body-sentence cache entries the kill run wrote. Every unique sentence
    # in the book was synthesized exactly once across both runs.
    resumed_texts = [call[0] for call in resumer.calls]
    assert not set(resumed_texts) & set(ch1_texts)
    combined = [call[0] for call in killer.calls] + resumed_texts
    all_unique = {text for chapter in script_all for text in chapter}
    assert sorted(combined) == sorted(all_unique)
    assert len(combined) == len(set(combined))

    # Identical-bundle definition: uninterrupted build elsewhere, compare
    # byte-for-byte except manifest.created_at.
    out_ref = tmp_path / "out-ref"
    run_build(
        epub_path,
        work_root=tmp_path / "work-ref",
        out_dir=out_ref,
        engine=FakeEngine(),
        show_progress=False,
    )
    diffs = compare_bundles(out_ref, out_kill)
    assert diffs == [], diffs
    assert validate_bundle(out_kill).ok


# ---------------------------------------------------------------------------
# (b) --strict aborts fast vs non-strict renders on, then reports
# ---------------------------------------------------------------------------


def test_strict_aborts_on_first_error(tmp_path: Path) -> None:
    _needs_ffmpeg()
    epub_path = _make_epub(
        tmp_path / "book.epub",
        ["Chapter One", "Chapter Two", "Chapter Three"],
        marker_chapter=2,
    )
    out = tmp_path / "out"
    with pytest.raises(BuildError, match="chapter 2 failed"):
        run_build(
            epub_path,
            work_root=tmp_path / "work",
            out_dir=out,
            engine=FailingEngine(),
            strict=True,
            show_progress=False,
        )
    book_id, _ = book_id_for_file(epub_path)
    render = tmp_path / "work" / book_id / "render"
    assert (render / "audio" / "ch001.mp3").is_file()  # finished before the failure
    assert not (render / "audio" / "ch003.mp3").exists()  # never attempted
    assert not (out / "manifest.json").exists()  # no bundle on abort
    log = (tmp_path / "work" / book_id / "scribe.log").read_text(encoding="utf-8")
    assert "chapter 2" in log and "FAILED" in log and "aborted (strict)" in log


def test_nonstrict_skips_bad_sentence_and_writes_bundle(tmp_path: Path) -> None:
    """One bad sentence no longer kills its chapter: brief silence keeps
    sids/timings contiguous, the bundle ships, the skip is logged."""
    _needs_ffmpeg()
    epub_path = _make_epub(
        tmp_path / "book.epub",
        ["Chapter One", "Chapter Two", "Chapter Three"],
        marker_chapter=2,
    )
    out = tmp_path / "out"
    result = run_build(
        epub_path,
        work_root=tmp_path / "work",
        out_dir=out,
        engine=FailingEngine(),
        strict=False,
        show_progress=False,
    )
    assert isinstance(result, BuildResult)
    assert result.failed == []
    assert (out / "manifest.json").is_file()  # gaps never ship; skips do
    assert validate_bundle(out).ok
    book_id, _ = book_id_for_file(epub_path)
    render = tmp_path / "work" / book_id / "render"
    assert (render / "audio" / "ch002.mp3").is_file()
    log = (tmp_path / "work" / book_id / "scribe.log").read_text(encoding="utf-8")
    assert "sentence" in log and "skipped" in log
    assert "1 skipped" in log


def test_nonstrict_continues_past_chapter_failure(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """A chapter-level failure (encode blows up) still fails the chapter:
    chapter 3 renders despite chapter 2, then the build reports instead
    of shipping."""
    _needs_ffmpeg()
    epub_path = _make_epub(
        tmp_path / "book.epub",
        ["Chapter One", "Chapter Two", "Chapter Three"],
    )
    out = tmp_path / "out"
    monkeypatch.setattr(
        build_module,
        "encode_assembled_chapter",
        FlakyEncode(build_module.encode_assembled_chapter, "ch002"),
    )
    with pytest.raises(BuildError, match="chapter 2"):
        run_build(
            epub_path,
            work_root=tmp_path / "work",
            out_dir=out,
            engine=FakeEngine(),
            strict=False,
            show_progress=False,
        )
    book_id, _ = book_id_for_file(epub_path)
    render = tmp_path / "work" / book_id / "render"
    # Continued past the failure: chapter 3 rendered despite chapter 2.
    assert (render / "audio" / "ch003.mp3").is_file()
    assert (render / "text" / "ch003.json").is_file()
    assert not (out / "manifest.json").exists()  # gaps cannot ship: no bundle
    log = (tmp_path / "work" / book_id / "scribe.log").read_text(encoding="utf-8")
    assert "chapter 2" in log and "FAILED" in log


# ---------------------------------------------------------------------------
# (c) stale draft redrafts (no ffmpeg: freshness check only)
# ---------------------------------------------------------------------------


def test_stale_script_redrafts_on_source_change(tmp_path: Path) -> None:
    epub_path = _make_epub(tmp_path / "book.epub", ["Chapter One", "Chapter Two"])
    work_root = tmp_path / "work"
    first = run_draft(epub_path, work_root=work_root)
    assert first.script_path.is_file()

    # Tamper the stored sha: the script is now stale -> ensure_script redrafts.
    data = json.loads(first.script_path.read_text(encoding="utf-8"))
    data["source_sha256"] = "0" * 64
    first.script_path.write_text(json.dumps(data, sort_keys=True) + "\n", encoding="utf-8")

    info = ensure_script(epub_path, work_root=work_root)
    assert info.redrafted is True
    assert len(info.chapters) == 2
    fixed = json.loads(first.script_path.read_text(encoding="utf-8"))
    assert fixed["source_sha256"] == info.sha256 == first.sha256

    # Fresh now: no redraft, same chapters back.
    again = ensure_script(epub_path, work_root=work_root)
    assert again.redrafted is False
    assert [c.title for c in again.chapters] == [c.title for c in info.chapters]


# ---------------------------------------------------------------------------
# (d) inspect: valid fixture contents + clean errors on bad bundles
# ---------------------------------------------------------------------------


def test_inspect_valid_fixture_contents() -> None:
    result = inspect_bundle(FIXTURES / "valid-bundle")
    assert result.title == "Example Novel"
    assert result.author == "A. Author"
    assert [c.index for c in result.chapters] == [1, 2]
    assert [c.title for c in result.chapters] == ["Chapter One", "Chapter Two"]
    assert [c.duration_ms for c in result.chapters] == [1832400, 1640100]
    assert result.total_duration_ms == 1832400 + 1640100
    assert result.speakers == {"narrator": 2}
    assert result.chapters[0].samples == ["The rain had not stopped for three days."]
    assert result.chapters[1].samples == ["Morning came at last."]

    text = format_inspect(result)
    assert "Example Novel" in text and "A. Author" in text
    assert "[1] Chapter One" in text and "[2] Chapter Two" in text
    assert "1832400 ms" in text and "1640100 ms" in text
    assert "narrator: 2 sentences" in text
    assert "The rain had not stopped for three days." in text
    assert "Morning came at last." in text


def test_inspect_bad_bundle_clean_error(tmp_path: Path) -> None:
    with pytest.raises(InspectError, match="manifest.json"):
        inspect_bundle(tmp_path / "empty")
    with pytest.raises(InspectError, match="manifest.json"):
        inspect_bundle(FIXTURES / "bad-json")


def test_inspect_cli_exit_codes() -> None:
    runner = CliRunner()
    ok = runner.invoke(cli.app, ["inspect", str(FIXTURES / "valid-bundle")])
    assert ok.exit_code == 0, ok.output
    assert "Example Novel" in ok.output and "narrator: 2 sentences" in ok.output

    bad = runner.invoke(cli.app, ["inspect", str(FIXTURES / "bad-json")])
    assert bad.exit_code == 1
    assert "inspect failed" in bad.output
    assert "Traceback" not in bad.output


# ---------------------------------------------------------------------------
# (e) scribe.log + totals/RTF print contents
# ---------------------------------------------------------------------------


def test_scribe_log_and_totals(tmp_path: Path) -> None:
    _needs_ffmpeg()
    epub_path = _make_epub(tmp_path / "book.epub", ["Chapter One", "Chapter Two"])
    result = run_build(
        epub_path,
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        engine=FakeEngine(),
        show_progress=False,
    )
    assert result.chapters_total == 2
    assert (result.rendered, result.skipped) == (2, 0)
    assert result.total_audio_ms > 0
    assert result.total_sentences == sum(
        len(c) for c in _script_sentences(tmp_path / "work", result.book_id)
    )
    manifest = json.loads((tmp_path / "out" / "manifest.json").read_text(encoding="utf-8"))
    assert result.total_audio_ms == sum(c["duration_ms"] for c in manifest["chapters"])
    assert result.wall_seconds >= 0
    assert result.rtf > 0

    log_text = result.log_path.read_text(encoding="utf-8")
    assert "build start" in log_text
    assert "build done" in log_text
    assert f"total_audio_ms={result.total_audio_ms}" in log_text
    assert "real-time factor (RTF)" in log_text

    summary = format_summary(result)
    assert "total audio" in summary
    assert "wall time" in summary
    assert "real-time factor" in summary
    assert str(tmp_path / "out") in summary


def test_build_cli_prints_totals(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Thin CLI wiring: real library, fake engine, totals reach stdout."""
    _needs_ffmpeg()
    import build as build_module

    monkeypatch.setattr(build_module, "create_engine", lambda _models, **_k: FakeEngine())
    epub_path = _make_epub(tmp_path / "book.epub", ["Chapter One", "Chapter Two"])
    runner = CliRunner()
    outcome = runner.invoke(
        cli.app,
        [
            "build",
            str(epub_path),
            "--work-dir",
            str(tmp_path / "work"),
            "--out-dir",
            str(tmp_path / "out"),
            "--no-progress",
        ],
    )
    assert outcome.exit_code == 0, outcome.output
    assert "total audio" in outcome.output
    assert "wall time" in outcome.output
    assert "real-time factor" in outcome.output
    # RT3: the default tier reaches the render loop as a resolved worker count.
    book_id, _ = book_id_for_file(epub_path)
    log = (tmp_path / "work" / book_id / "scribe.log").read_text(encoding="utf-8")
    assert "workers=4" in log


def test_resolve_engines_genuine_typeerror_propagates(tmp_path, monkeypatch):
    from tts.kokoro import MODEL_FILES

    model, voices = (tmp_path / name for name in MODEL_FILES)
    model.touch()
    with voices.open("wb") as f:
        np.savez(f, af_heart=np.zeros(1))

    def buggy(models_dir, device):
        raise TypeError("genuine engine bug")

    monkeypatch.setattr(build_module, "create_engine", buggy)
    engines = build_module._resolve_engines({}, None, None, tmp_path, "auto", strict=True)
    engine = engines["kokoro"]
    assert engine.voices == ("af_heart",)
    with pytest.raises(TypeError, match="genuine engine bug"):
        engine.synth("Hello.", "af_heart", 1.0)


# ---------------------------------------------------------------------------
# Carry-over (SW8 review): no orphaned chapters on shrink; helper units
# ---------------------------------------------------------------------------


def test_shrinking_book_leaves_no_orphans(tmp_path: Path) -> None:
    """Same output dir reused for a shorter book: stale ch003 audio/text
    (bundle) gone, and stale render files gone; the bundle still validates."""
    _needs_ffmpeg()
    out = tmp_path / "out"
    big = _make_epub(tmp_path / "big.epub", ["Chapter One", "Chapter Two", "Chapter Three"])
    run_build(
        big,
        work_root=tmp_path / "work",
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert (out / "audio" / "ch003.mp3").is_file()
    assert (out / "text" / "ch003.json").is_file()

    small = _make_epub(tmp_path / "small.epub", ["Chapter One", "Chapter Two"])
    small_id, _ = book_id_for_file(small)
    stale_audio = tmp_path / "work" / small_id / "render" / "audio" / "ch009.mp3"
    stale_text = tmp_path / "work" / small_id / "render" / "text" / "ch009.json"
    stale_audio.parent.mkdir(parents=True, exist_ok=True)
    stale_text.parent.mkdir(parents=True, exist_ok=True)
    stale_audio.write_bytes(b"stale")
    stale_text.write_text("{}", encoding="utf-8")

    run_build(
        small,
        work_root=tmp_path / "work",
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert not (out / "audio" / "ch003.mp3").exists()
    assert not (out / "text" / "ch003.json").exists()
    assert not stale_audio.exists()
    assert not stale_text.exists()
    check = validate_bundle(out)
    assert check.ok, check.errors


def test_remove_stale_chapter_files_unit(tmp_path: Path) -> None:
    folder = tmp_path / "audio"
    folder.mkdir()
    for name in ("ch001.mp3", "ch002.mp3", "ch003.mp3", "ch010.mp3", "notes.txt", "chX.mp3"):
        (folder / name).write_bytes(b"x")
    removed = remove_stale_chapter_files(folder, keep=2, suffix=".mp3")
    assert [p.name for p in removed] == ["ch003.mp3", "ch010.mp3"]
    assert (folder / "ch001.mp3").is_file()
    assert (folder / "notes.txt").is_file()  # non-chapter files never touched
    assert remove_stale_chapter_files(tmp_path / "missing", keep=2, suffix=".mp3") == []


def test_compare_bundles_ignores_created_at_only(tmp_path: Path) -> None:
    first, second = tmp_path / "a", tmp_path / "b"
    for root in (first, second):
        (root / "audio").mkdir(parents=True)
        (root / "audio" / "ch001.mp3").write_bytes(b"\xff\xfb" * 100)
    created = ['"created_at": "2026-01-01T00:00:00Z"', '"created_at": "2027-05-05T05:05:05Z"']
    for root, stamp in zip((first, second), created):
        (root / "manifest.json").write_text(
            '{"id": "x", "title": "T", ' + stamp + "}\n", encoding="utf-8"
        )
    assert compare_bundles(first, second) == []

    (second / "audio" / "ch001.mp3").write_bytes(b"\xff\xfb" * 100 + b"\x00")
    assert compare_bundles(first, second) == ["audio/ch001.mp3: bytes differ"]

    (second / "audio" / "ch001.mp3").write_bytes(b"\xff\xfb" * 100)
    (second / "extra.txt").write_text("hi", encoding="utf-8")
    diffs = compare_bundles(first, second)
    assert len(diffs) == 1 and "extra.txt" in diffs[0]


# ---------------------------------------------------------------------------
# (f) resume fingerprint: title edits, pause-constant edits, BUFFER_VERSION
# ---------------------------------------------------------------------------


def test_title_only_edit_rerenders_that_chapter(tmp_path: Path) -> None:
    """Same sentences but a new chapter title must re-render that chapter.

    The title flows into the shipped JSON (and the manifest), so the render
    fingerprint covers it: editing only ``script.json`` chapter 1's title
    re-renders chapter 1 and skips chapter 2.
    """
    _needs_ffmpeg()
    epub_path = _make_epub(tmp_path / "book.epub", ["Chapter One", "Chapter Two"])
    work_root = tmp_path / "work"
    out = tmp_path / "out"
    first = run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert (first.rendered, first.skipped) == (2, 0)

    book_id, _ = book_id_for_file(epub_path)
    script_path = work_root / book_id / SCRIPT_FILENAME
    data = json.loads(script_path.read_text(encoding="utf-8"))
    assert data["chapters"][0]["title"] == "Chapter One"
    data["chapters"][0]["title"] = "Chapter One (Renamed)"
    script_path.write_text(json.dumps(data, sort_keys=True) + "\n", encoding="utf-8")

    second = run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert (second.rendered, second.skipped) == (1, 1)

    render_data = json.loads(
        (work_root / book_id / "render" / "text" / "ch001.json").read_text(encoding="utf-8")
    )
    assert render_data["title"] == "Chapter One (Renamed)"
    manifest = json.loads((out / "manifest.json").read_text(encoding="utf-8"))
    assert manifest["chapters"][0]["title"] == "Chapter One (Renamed)"
    assert validate_bundle(out).ok


def test_buffer_version_bump_rerenders_all(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """Bumping BUFFER_VERSION re-renders every chapter once.

    The manual version covers only buffer/timing-construction changes that
    constants cannot capture; pause/loudness/encode edits are fingerprinted
    automatically (see the pause-constant test below). Any bump invalidates
    all renders.
    """
    _needs_ffmpeg()
    import build as build_module

    epub_path = _make_epub(tmp_path / "book.epub", ["Chapter One", "Chapter Two"])
    work_root = tmp_path / "work"
    out = tmp_path / "out"
    first = run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert (first.rendered, first.skipped) == (2, 0)

    # Rerun without a bump skips everything (sanity: fingerprint is stable).
    steady = run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert (steady.rendered, steady.skipped) == (0, 2)

    monkeypatch.setattr(build_module, "BUFFER_VERSION", build_module.BUFFER_VERSION + 1)
    bumped = run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert (bumped.rendered, bumped.skipped) == (2, 0)
    assert validate_bundle(out).ok


def test_pause_constant_change_rerenders_all(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """Changing a pause constant value re-renders every chapter once.

    The fingerprint reads the ACTUAL ``audio.assemble`` pause values (no
    hand-bumped int), so editing a pause length invalidates renders
    automatically — forgetting a bump cannot silently reuse stale audio.
    """
    _needs_ffmpeg()
    import audio.assemble as assemble_module

    epub_path = _make_epub(tmp_path / "book.epub", ["Chapter One", "Chapter Two"])
    work_root = tmp_path / "work"
    out = tmp_path / "out"
    first = run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert (first.rendered, first.skipped) == (2, 0)

    steady = run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert (steady.rendered, steady.skipped) == (0, 2)

    monkeypatch.setattr(
        assemble_module, "PAUSE_SENTENCE_MS", assemble_module.PAUSE_SENTENCE_MS + 50
    )
    changed = run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert (changed.rendered, changed.skipped) == (2, 0)
    assert validate_bundle(out).ok


# ---------------------------------------------------------------------------
# (SW2) per-engine routing: a piper narrator renders through piper
# ---------------------------------------------------------------------------


class PiperFakeEngine(FakeEngine):
    """Piper stand-in: its own voice list and version (cache separation)."""

    @property
    def voices(self) -> tuple[str, ...]:
        return ("pv-one",)

    @property
    def engine_version(self) -> str:
        return "piper-fake-1"


def test_piper_narrator_build_routes_and_records_engine(tmp_path: Path) -> None:
    """SW2 end to end: switching the narrator entry to piper re-renders
    through the injected piper engine, and the manifest records it."""
    _needs_ffmpeg()
    epub_path = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    work_root = tmp_path / "work"
    out = tmp_path / "out"
    run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    book_id, _ = book_id_for_file(epub_path)
    cast_path = work_root / book_id / CAST_FILENAME
    cast = read_cast(cast_path)
    cast["narrator"]["engine"] = "piper"
    cast["narrator"]["voice"] = "pv-one"
    write_cast(cast_path, cast)

    kokoro = FakeEngine()
    piper = PiperFakeEngine()
    second = run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=kokoro,
        extra_engines={"piper": piper},
        show_progress=False,
    )
    assert (second.rendered, second.skipped) == (1, 0)  # engine switch re-renders
    assert piper.calls  # sentences actually synthesized through piper
    assert not kokoro.calls  # narration no longer touches kokoro
    assert validate_bundle(out).ok
    manifest = json.loads((out / "manifest.json").read_text(encoding="utf-8"))
    assert manifest["voices"]["narrator"]["engine"] == "piper"
    assert manifest["voices"]["narrator"]["voice"] == "pv-one"


def test_missing_piper_engine_is_build_error(tmp_path: Path) -> None:
    """A piper cast with no piper engine and no models fails cleanly."""
    _needs_ffmpeg()
    epub_path = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    work_root = tmp_path / "work"
    out = tmp_path / "out"
    run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    book_id, _ = book_id_for_file(epub_path)
    cast_path = work_root / book_id / CAST_FILENAME
    cast = read_cast(cast_path)
    cast["narrator"]["engine"] = "piper"
    cast["narrator"]["voice"] = "pv-one"
    write_cast(cast_path, cast)
    with pytest.raises(BuildError, match="Piper"):
        run_build(
            epub_path,
            work_root=work_root,
            out_dir=out,
            engine=FakeEngine(),
            models_dir=tmp_path / "no-models",
            show_progress=False,
        )


# ---------------------------------------------------------------------------
# (g) torn-file resume: truncated MP3, missing JSON, corrupt JSON, half bundle
# ---------------------------------------------------------------------------


def test_truncated_mp3_rerenders(tmp_path: Path) -> None:
    """A kill mid-encode leaves a short MP3: ffprobe drift forces re-render."""
    _needs_ffmpeg()
    epub_path = _make_epub(tmp_path / "book.epub", ["Chapter One", "Chapter Two"])
    work_root = tmp_path / "work"
    out = tmp_path / "out"
    run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    book_id, _ = book_id_for_file(epub_path)
    mp3 = work_root / book_id / "render" / "audio" / "ch001.mp3"
    raw = mp3.read_bytes()
    assert len(raw) > 2048  # real MP3, so halving moves duration well past 50 ms
    mp3.write_bytes(raw[: len(raw) // 2])

    second = run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert (second.rendered, second.skipped) == (1, 1)
    assert validate_bundle(out).ok


def test_mp3_without_json_rerenders(tmp_path: Path) -> None:
    """MP3 present but its chapter JSON missing (kill between files): re-render."""
    _needs_ffmpeg()
    epub_path = _make_epub(tmp_path / "book.epub", ["Chapter One", "Chapter Two"])
    work_root = tmp_path / "work"
    out = tmp_path / "out"
    run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    book_id, _ = book_id_for_file(epub_path)
    missing = work_root / book_id / "render" / "text" / "ch001.json"
    assert missing.is_file()
    assert (work_root / book_id / "render" / "audio" / "ch001.mp3").is_file()
    missing.unlink()

    second = run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert (second.rendered, second.skipped) == (1, 1)
    assert missing.is_file()
    assert validate_bundle(out).ok


def test_corrupt_chapter_json_rerenders(tmp_path: Path) -> None:
    """Half-written render JSON (truncated bytes): parse fails, re-render."""
    _needs_ffmpeg()
    epub_path = _make_epub(tmp_path / "book.epub", ["Chapter One", "Chapter Two"])
    work_root = tmp_path / "work"
    out = tmp_path / "out"
    run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    book_id, _ = book_id_for_file(epub_path)
    torn = work_root / book_id / "render" / "text" / "ch001.json"
    torn.write_text("{ half-written", encoding="utf-8")

    second = run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert (second.rendered, second.skipped) == (1, 1)
    assert validate_bundle(out).ok


def test_half_written_bundle_from_aborted_run_repairs(tmp_path: Path) -> None:
    """Abort via fail_after, plant torn bundle files, resume rewrites valid bundle.

    The aborted run writes no manifest; the planted half-written bundle
    (truncated audio + unparseable manifest, as a kill during write_bundle
    could leave) must be fully overwritten by the resume, matching an
    uninterrupted reference build except manifest.created_at.
    """
    _needs_ffmpeg()
    epub_path = _make_epub(tmp_path / "book.epub", ["Chapter One", "Chapter Two"])
    work_kill = tmp_path / "work-kill"
    out_kill = tmp_path / "out-kill"
    with pytest.raises(BuildError, match="simulated failure"):
        run_build(
            epub_path,
            work_root=work_kill,
            out_dir=out_kill,
            engine=FakeEngine(),
            fail_after=1,
            show_progress=False,
        )
    assert not (out_kill / "manifest.json").exists()

    # Simulate a kill mid-write: partial audio plus a torn manifest.
    (out_kill / "audio").mkdir(parents=True, exist_ok=True)
    (out_kill / "text").mkdir(parents=True, exist_ok=True)
    (out_kill / "audio" / "ch001.mp3").write_bytes(b"half-written")
    (out_kill / "manifest.json").write_text("{ half-written", encoding="utf-8")

    resumed = run_build(
        epub_path,
        work_root=work_kill,
        out_dir=out_kill,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert resumed.failed == []
    assert (resumed.skipped, resumed.rendered) == (1, 1)
    assert validate_bundle(out_kill).ok

    out_ref = tmp_path / "out-ref"
    run_build(
        epub_path,
        work_root=tmp_path / "work-ref",
        out_dir=out_ref,
        engine=FakeEngine(),
        show_progress=False,
    )
    assert compare_bundles(out_ref, out_kill) == []


# ---------------------------------------------------------------------------
# (h) guarded CBR gate: probe without cbr_frames re-renders, never aborts
# ---------------------------------------------------------------------------


@pytest.mark.parametrize("after_replace", [False, True])
def test_interrupted_recast_never_reuses_wrong_take(tmp_path, monkeypatch, after_replace):
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    options = dict(work_root=tmp_path / "work", show_progress=False)
    first = run_build(source, engine=FakeEngine(), out_dir=tmp_path / "original", **options)
    mp3 = first.work_dir / "render/audio/ch001.mp3"
    original = _sha(mp3)

    class NewTake(FakeEngine):
        def synth(self, *args):
            return -super().synth(*args)

    class PowerLoss(BaseException):
        pass

    replace = Path.replace

    def interrupt_replace(path, target):
        result = replace(path, target)
        if target == mp3:
            raise PowerLoss
        return result

    def interrupt_encode(*args, **kwargs):
        raise PowerLoss

    with monkeypatch.context() as patch, pytest.raises(PowerLoss):
        if after_replace:
            patch.setattr(Path, "replace", interrupt_replace)
        else:
            patch.setattr(build_module, "encode_assembled_chapter", interrupt_encode)
        run_build(source, engine=NewTake("new"), out_dir=tmp_path / "aborted", **options)

    assert (_sha(mp3) != original) == after_replace
    engine = FakeEngine() if after_replace else NewTake("new")
    result = run_build(source, engine=engine, out_dir=tmp_path / "retry", **options)
    assert result.rendered == 1
    assert (_sha(result.bundle_dir / "audio/ch001.mp3") == original) == after_replace
    assert _sha(first.bundle_dir / "audio/ch001.mp3") == original


def test_slow_encoders_bound_assembled_chapters(tmp_path, monkeypatch):
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", [f"Chapter {i}" for i in range(8)])
    assemble = build_module.assemble_chapter
    encode = build_module.encode_assembled_chapter
    lock = threading.Lock()
    full = threading.Event()
    overflow = threading.Event()
    pending = 0

    def count_assembly(*args, **kwargs):
        nonlocal pending
        result = assemble(*args, **kwargs)
        with lock:
            pending += 1
            if pending == 4:
                full.set()
            if pending > 4:
                overflow.set()
        return result

    def slow_encode(*args, **kwargs):
        nonlocal pending
        assert full.wait(10)
        overflow.wait(0.25)
        result = encode(*args, **kwargs)
        with lock:
            pending -= 1
        return result

    monkeypatch.setattr(build_module, "assemble_chapter", count_assembly)
    monkeypatch.setattr(build_module, "encode_assembled_chapter", slow_encode)
    result = run_build(
        source,
        engine=FakeEngine(),
        workers=2,
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        show_progress=False,
    )
    assert not overflow.is_set()
    assert pending == 0
    assert validate_bundle(result.bundle_dir).ok


def test_cancel_during_encode_preserves_completed_take(tmp_path, monkeypatch):
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    options = dict(work_root=tmp_path / "work", out_dir=tmp_path / "out", show_progress=False)
    first = run_build(source, engine=FakeEngine(), **options)
    original = _sha(first.bundle_dir / "audio/ch001.mp3")
    stop = threading.Event()
    encode = build_module.encode_assembled_chapter

    def cancel(*args, **kwargs):
        encode(*args, **kwargs)
        stop.set()

    with monkeypatch.context() as patch, pytest.raises(BuildStoppedError):
        patch.setattr(build_module, "encode_assembled_chapter", cancel)
        run_build(source, engine=FakeEngine("new"), stop_event=stop, **options)
    assert _sha(first.bundle_dir / "audio/ch001.mp3") == original
    assert run_build(source, engine=FakeEngine(), **options).skipped == 1


@pytest.mark.parametrize("damage", ["missing", "overlap", "bounds", "legacy", "wrong_audio"])
def test_resume_repairs_only_damaged_chapter(tmp_path, damage):
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["Chapter One", "Chapter Two"])
    options = dict(
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        engine=FakeEngine(),
        show_progress=False,
    )
    first = run_build(source, **options)
    path = first.work_dir / "render/text/ch002.json"
    raw = json.loads(path.read_text(encoding="utf-8"))
    sentences = [s for b in raw["blocks"] for s in b.get("sentences", [])]
    if damage == "missing":
        del sentences[0]["start_ms"]
    elif damage == "overlap":
        sentences[1]["start_ms"] = 0
    elif damage == "bounds":
        sentences[-1]["end_ms"] = raw["duration_ms"] + 1
    elif damage == "legacy":
        raw.pop("audio_sha256", None)
    else:
        raw["audio_sha256"] = "0" * 64
    path.write_text(json.dumps(raw), encoding="utf-8")
    retry = run_build(source, **options)
    assert (retry.rendered, retry.skipped) == (1, 1)
    assert validate_bundle(retry.bundle_dir).ok


def test_missing_cbr_attribute_rerenders(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    """A probe object lacking ``cbr_frames`` must re-render, not raise.

    The gate lives outside the per-chapter try in ``run_build``, so an
    unguarded ``probe.cbr_frames`` access would abort the whole build with
    ``AttributeError``. Missing/None counts as "not known-CBR" -> ``None``.
    """
    import types

    import build as build_module
    from bundle.models import Block, ChapterFile, Sentence

    sentence = Sentence(
        sid=1,
        speaker="narrator",
        start_ms=0,
        end_ms=100,
        text="Hello world.",
        spans=[],
    )
    block = Block(id=1, type="para", level=None, text=None, sentences=[sentence])
    script_chapter = ChapterFile(
        spec_version="1.0",
        chapter=1,
        title="Chapter One",
        duration_ms=600,
        blocks=[block],
    )
    cast = {"narrator": {"voice": "v", "speed": 1.0}}
    engine = FakeEngine()
    fingerprint = build_module._fingerprint(cast, {"kokoro": engine}, script_chapter)

    json_path = tmp_path / "ch001.json"
    mp3_path = tmp_path / "ch001.mp3"
    payload = dict(script_chapter.to_dict())
    payload[build_module.RENDER_FINGERPRINT_KEY] = fingerprint
    mp3_path.write_bytes(b"\xff\xfb" * 100)
    payload.update(audio_sha256=_sha(mp3_path), fallback_silence_ms={})
    json_path.write_text(json.dumps(payload, sort_keys=True) + "\n", encoding="utf-8")

    # No cbr_frames attribute at all -> re-render, not AttributeError.
    bare = types.SimpleNamespace(duration_ms=600)
    assert not hasattr(bare, "cbr_frames")
    monkeypatch.setattr(build_module, "probe_audio_ffprobe", lambda _p: bare)
    assert build_module.chapter_up_to_date(script_chapter, json_path, mp3_path, fingerprint) is None

    # Explicit None -> also re-render.
    none_cbr = types.SimpleNamespace(duration_ms=600, cbr_frames=None)
    monkeypatch.setattr(build_module, "probe_audio_ffprobe", lambda _p: none_cbr)
    assert build_module.chapter_up_to_date(script_chapter, json_path, mp3_path, fingerprint) is None

    # Sanity: intact CBR probe still hits.
    good = types.SimpleNamespace(duration_ms=600, cbr_frames=True)
    monkeypatch.setattr(build_module, "probe_audio_ffprobe", lambda _p: good)
    hit = build_module.chapter_up_to_date(script_chapter, json_path, mp3_path, fingerprint)
    assert hit is not None and hit.title == "Chapter One"


# ---------------------------------------------------------------------------
# (e) RT2: chapter worker pool — overlap, identical bytes, stop, failure
# ---------------------------------------------------------------------------


class CountingSleepyEngine(FakeEngine):
    """FakeEngine that sleeps in synth and records how many synths overlap."""

    def __init__(self, delay: float = 0.3) -> None:
        super().__init__()
        self.delay = delay
        self.in_flight = 0
        self.max_in_flight = 0
        self._lock = threading.Lock()

    def synth(self, text: str, voice: str, speed: float) -> np.ndarray:
        with self._lock:
            self.in_flight += 1
            self.max_in_flight = max(self.max_in_flight, self.in_flight)
        try:
            time.sleep(self.delay)
            return super().synth(text, voice, speed)
        finally:
            with self._lock:
                self.in_flight -= 1


def test_workers_render_chapters_in_parallel(tmp_path: Path) -> None:
    """Four chapters render at once with four workers, one at a time with one.

    Overlap is read off the engine (how many synths were in flight
    together), not off the wall clock, so a loaded machine cannot turn this
    into a flaky timing test.
    """
    _needs_ffmpeg()
    epub_path = _make_epub(tmp_path / "book.epub", ["One", "Two", "Three", "Four"])

    def build(tag: str, workers: int) -> int:
        engine = CountingSleepyEngine()
        result = run_build(
            epub_path,
            work_root=tmp_path / f"work-{tag}",
            out_dir=tmp_path / f"out-{tag}",
            engine=engine,
            workers=workers,
            show_progress=False,
        )
        assert result.rendered == 4 and result.failed == []
        return engine.max_in_flight

    assert build("serial", 1) == 1
    # All four workers reach their first sentence inside the sleep window.
    assert build("parallel", 4) >= 3


def _make_distinct_epub(path: Path, titles: list[str], per_chapter: int = 25) -> Path:
    """EPUB whose chapters hold distinctly-worded sentences.

    ``_make_epub`` repeats one sentence, so its chapters share sentence-cache
    entries; a cache hit returns PCM_24-quantized audio while a miss returns
    the engine's raw float32 (about 1e-8 apart), which makes byte comparison
    between a cold and a warm chapter meaningless. Distinct words per chapter
    keep each chapter's sentence audio its own.
    """
    book = epub.EpubBook()
    book.set_identifier("test-build-book-distinct")
    book.set_title("Distinct Sentences Book")
    book.set_language("en")
    book.add_author("Build Author")
    items = []
    for pos, title in enumerate(titles, start=1):
        body = " ".join(
            f"The quiet alder fox of chapter {pos} crosses mossy hill number {i} at dawn."
            for i in range(per_chapter)
        )
        item = epub.EpubHtml(title=title, file_name=f"ch{pos}.xhtml", lang="en")
        item.content = f"<h1>{title}</h1><p>{body}</p>"
        book.add_item(item)
        items.append(item)
    book.toc = [
        epub.Link(f"ch{pos}.xhtml", title, f"ch{pos}") for pos, title in enumerate(titles, 1)
    ]
    book.add_item(epub.EpubNcx())
    book.add_item(epub.EpubNav())
    book.spine = items
    epub.write_epub(str(path), book)
    return path


def test_workers_produce_the_identical_bundle(tmp_path: Path) -> None:
    """workers=4 writes the same bundle bytes as workers=1; only the event
    order changes, and the cumulative event totals match the run totals."""
    _needs_ffmpeg()
    epub_path = _make_distinct_epub(tmp_path / "book.epub", ["One", "Two", "Three", "Four"])
    serial = run_build(
        epub_path,
        work_root=tmp_path / "work-1",
        out_dir=tmp_path / "out-1",
        engine=FakeEngine(),
        workers=1,
        show_progress=False,
    )
    events: list[dict] = []
    parallel = run_build(
        epub_path,
        work_root=tmp_path / "work-4",
        out_dir=tmp_path / "out-4",
        engine=FakeEngine(),
        workers=4,
        show_progress=False,
        progress_listener=events.append,
    )
    assert compare_bundles(serial.bundle_dir, parallel.bundle_dir) == []
    assert validate_bundle(parallel.bundle_dir).ok
    # build_done carries the same sentence totals the summary reports, and
    # no sentence event ever reports a smaller total than the one before it
    # (the emit lock's job: workers emit out of chapter order).
    done = [e for e in events if e["event"] == "build_done"]
    assert len(done) == 1
    assert done[0]["cached"] == parallel.cache_hits
    assert done[0]["rendered"] == parallel.cache_misses
    counters = [e["cached"] + e["rendered"] for e in events if e["event"] == "sentence"]
    assert counters == sorted(counters)
    assert counters[-1] == parallel.cache_hits + parallel.cache_misses


def test_workers_stop_cleans_partials_and_resumes(tmp_path: Path) -> None:
    """A stop with four chapters in flight leaves no torn chapter, ships no
    bundle, and the resume finishes the book."""
    _needs_ffmpeg()
    epub_path = _make_epub(tmp_path / "book.epub", ["One", "Two", "Three", "Four"])
    work_root = tmp_path / "work"
    out = tmp_path / "out"
    stop = threading.Event()
    seen = 0

    def _watch(event: dict) -> None:
        nonlocal seen
        if event["event"] == "sentence":
            seen += 1
            if seen >= 30:  # four workers are mid-chapter here
                stop.set()

    with pytest.raises(BuildStoppedError, match="stopped"):
        run_build(
            epub_path,
            work_root=work_root,
            out_dir=out,
            engine=FakeEngine(),
            workers=4,
            show_progress=False,
            progress_listener=_watch,
            stop_event=stop,
        )
    book_id, _ = book_id_for_file(epub_path)
    render = work_root / book_id / "render"
    for mp3 in sorted((render / "audio").glob("ch*.mp3")):
        assert (render / "text" / f"{mp3.stem}.json").is_file(), f"torn {mp3.name}"
    assert not (out / "manifest.json").exists()
    log = (work_root / book_id / "scribe.log").read_text(encoding="utf-8")
    assert "stopped (partial cleaned)" in log
    # Every worker that sees the stop writes the log, so only the tail may go
    # in per call: one header, one line per line, however many writers.
    assert log.count("build start:") == 1
    assert log.count("stopped (partial cleaned)") <= 4
    resumed = run_build(
        epub_path,
        work_root=work_root,
        out_dir=out,
        engine=FakeEngine(),
        workers=4,
        show_progress=False,
    )
    assert resumed.failed == []
    assert validate_bundle(out).ok


def test_workers_nonstrict_failure_records_and_continues(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """One chapter blowing up under workers=4 fails that chapter only: the
    others still render, no bundle ships, and the log names the failure."""
    _needs_ffmpeg()
    epub_path = _make_epub(tmp_path / "book.epub", ["One", "Two", "Three", "Four"])
    out = tmp_path / "out"
    monkeypatch.setattr(
        build_module,
        "encode_assembled_chapter",
        FlakyEncode(build_module.encode_assembled_chapter, "ch002"),
    )
    with pytest.raises(BuildError, match="chapter 2"):
        run_build(
            epub_path,
            work_root=tmp_path / "work",
            out_dir=out,
            engine=FakeEngine(),
            workers=4,
            strict=False,
            show_progress=False,
        )
    book_id, _ = book_id_for_file(epub_path)
    render = tmp_path / "work" / book_id / "render"
    assert (render / "audio" / "ch004.mp3").is_file()
    assert not (out / "manifest.json").exists()
    log = (tmp_path / "work" / book_id / "scribe.log").read_text(encoding="utf-8")
    assert "chapter 2" in log and "FAILED" in log


def test_workers_must_be_at_least_one(tmp_path: Path) -> None:
    epub_path = _make_epub(tmp_path / "book.epub", ["One"])
    with pytest.raises(BuildError, match="bad-workers"):
        run_build(
            epub_path,
            work_root=tmp_path / "work",
            out_dir=tmp_path / "out",
            engine=FakeEngine(),
            workers=0,
            show_progress=False,
        )


# ---------------------------------------------------------------------------
# (f) RT3: --render-speed tiers
# ---------------------------------------------------------------------------


def test_workers_for_speed_tiers(monkeypatch: pytest.MonkeyPatch) -> None:
    assert workers_for_speed("slow") == 1
    assert workers_for_speed("balanced") == 4
    assert workers_for_speed(" Balanced ") == 4
    monkeypatch.setattr(build_module.os, "cpu_count", lambda: 20)
    assert workers_for_speed("fast") == 8
    monkeypatch.setattr(build_module.os, "cpu_count", lambda: 4)
    assert workers_for_speed("fast") == 3
    monkeypatch.setattr(build_module.os, "cpu_count", lambda: 1)
    assert workers_for_speed("fast") == 2  # floor: a render still overlaps
    monkeypatch.setattr(build_module.os, "cpu_count", lambda: 64)
    assert workers_for_speed("fast") == 8  # the measured knee, not the ceiling
    with pytest.raises(BuildError, match="bad-speed"):
        workers_for_speed("nope")


def test_recent_rtf_scales_by_run_workers(tmp_path: Path) -> None:
    """RT3: a chapter's wall time is measured under contention, so each
    entry counts for the workers of its own run (no key = serial = 1)."""
    work = tmp_path / "work"
    work.mkdir()
    (work / "build_stats.json").write_text(
        json.dumps(
            [
                {"chapter": 1, "audio_ms": 120_000, "wall_s": 30.0},  # 4x serial
                {"chapter": 2, "audio_ms": 240_000, "wall_s": 120.0, "workers": 8},
            ]
        ),
        encoding="utf-8",
    )
    # (120/30 * 1 + 240/120 * 8) / 2 = (4 + 16) / 2
    assert build_module._recent_rtf(work) == pytest.approx(10.0)


def test_cli_rejects_unknown_render_speed(tmp_path: Path) -> None:
    epub_path = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    outcome = CliRunner().invoke(
        cli.app,
        [
            "build",
            str(epub_path),
            "--work-dir",
            str(tmp_path / "work"),
            "--out-dir",
            str(tmp_path / "out"),
            "--no-progress",
            "--render-speed",
            "nope",
        ],
    )
    assert outcome.exit_code == 1
    assert "bad-speed" in outcome.output
    # The dry run resolves the tier too: a typo must not pass --plan.
    planned = CliRunner().invoke(
        cli.app,
        [
            "build",
            str(epub_path),
            "--work-dir",
            str(tmp_path / "work"),
            "--no-progress",
            "--plan",
            "--render-speed",
            "nope",
        ],
    )
    assert planned.exit_code == 1
    assert "bad-speed" in planned.output
