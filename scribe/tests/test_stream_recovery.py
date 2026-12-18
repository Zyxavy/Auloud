"""Recovery behavior for the streaming encoder used by real Scribe builds."""

from __future__ import annotations

import json
import threading
from pathlib import Path

import numpy as np
import pytest

import build as build_module
from audio.stream import StreamChapter
from build import BuildError, BuildStoppedError, run_build
from bundle.validate import validate_bundle
from draft import book_id_for_file
from test_build import FakeEngine, _make_epub, _needs_ffmpeg


class LongSentenceEngine(FakeEngine):
    def synth(self, text: str, voice: str, speed: float) -> np.ndarray:
        return np.tile(super().synth(text, voice, speed), 30)


def _capture_streams(monkeypatch: pytest.MonkeyPatch) -> list[StreamChapter]:
    captured: list[StreamChapter] = []
    assemble = build_module.assemble_chapter

    def capture(*args, **kwargs):
        stream = assemble(*args, **kwargs)
        captured.append(stream)
        return stream

    monkeypatch.setattr(build_module, "assemble_chapter", capture)
    return captured


def _pending_files(work: Path) -> list[Path]:
    return list(work.rglob("*.pending.*"))


def test_cancel_after_pcm_reaches_ffmpeg_cleans_partial_files_and_spool(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    work = tmp_path / "work"
    stopped = threading.Event()
    captured = _capture_streams(monkeypatch)
    original = StreamChapter.pcm16_chunks

    def cancel_after_first_chunk(self):
        for chunk in original(self):
            yield chunk
            stopped.set()

    monkeypatch.setattr(StreamChapter, "pcm16_chunks", cancel_after_first_chunk)
    with pytest.raises(BuildStoppedError):
        run_build(
            source,
            engine=LongSentenceEngine(),
            work_root=work,
            out_dir=tmp_path / "out",
            stop_event=stopped,
            show_progress=False,
        )

    assert stopped.is_set()
    assert captured and captured[0].spool.closed
    assert not _pending_files(work)
    book_id, _ = book_id_for_file(source)
    render = work / book_id / "render"
    assert not (render / "audio/ch001.mp3").exists()
    assert not (render / "text/ch001.json").exists()


def test_encoder_error_cleans_pending_files_and_resume_reuses_speech_cache(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["Chapter One"])
    work = tmp_path / "work"
    captured = _capture_streams(monkeypatch)
    engine = FakeEngine()
    monkeypatch.setattr("audio.encode.AUDIO_CODEC", "codec-that-does-not-exist")

    with pytest.raises(BuildError, match="failed to encode"):
        run_build(
            source,
            engine=engine,
            work_root=work,
            out_dir=tmp_path / "first-out",
            strict=True,
            show_progress=False,
        )

    assert engine.calls
    assert captured and captured[0].spool.closed
    assert not _pending_files(work)
    book_id, _ = book_id_for_file(source)
    render = work / book_id / "render"
    assert not (render / "audio/ch001.mp3").exists()
    assert not (render / "text/ch001.json").exists()

    monkeypatch.setattr("audio.encode.AUDIO_CODEC", "libmp3lame")
    resumer = FakeEngine()
    result = run_build(
        source,
        engine=resumer,
        work_root=work,
        out_dir=tmp_path / "resumed-out",
        strict=True,
        show_progress=False,
    )

    assert result.rendered == 1
    assert resumer.calls == []
    assert validate_bundle(result.bundle_dir).ok
    manifest = json.loads((result.bundle_dir / "manifest.json").read_text(encoding="utf-8"))
    assert (result.bundle_dir / manifest["chapters"][0]["audio"]).is_file()
