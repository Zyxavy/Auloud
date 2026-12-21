# SPDX-License-Identifier: AGPL-3.0-or-later

import json
import subprocess
from pathlib import Path

import numpy as np
import pytest

from audio.assemble import PAUSE_SENTENCE_MS
from build import BuildError, format_summary, plan_build, run_build
from bundle.models import ChapterFile
from bundle.validate import validate_bundle
from test_build import FAIL_MARKER, FailingEngine, FakeEngine, _make_epub, _needs_ffmpeg, _sha


def _line_and_peak(bundle: Path) -> tuple[int, float]:
    chapter = ChapterFile.from_dict(json.loads((bundle / "text/ch007.json").read_bytes()))
    line = next(s for s in chapter.sentences_in_order() if s.text == FAIL_MARKER)
    pcm = subprocess.check_output(
        [
            "ffmpeg",
            "-v",
            "error",
            "-i",
            str(bundle / "audio/ch007.mp3"),
            "-ar",
            "24000",
            "-ac",
            "1",
            "-f",
            "f32le",
            "-",
        ]
    )
    samples = np.frombuffer(pcm, dtype="<f4")
    segment = samples[line.start_ms * 24 : line.end_ms * 24]
    return line.sid, float(np.max(np.abs(segment)))


def test_strict_resume_restores_missing_speech_in_range(tmp_path: Path) -> None:
    _needs_ffmpeg()
    source = _make_epub(
        tmp_path / "book.epub", [f"Chapter {n}" for n in range(1, 222)], marker_chapter=207
    )
    options = dict(work_root=tmp_path / "work", chapters="201-220", show_progress=False)
    previous = tmp_path / "previous"
    first = run_build(source, out_dir=previous, engine=FailingEngine(), **options)
    sid, peak = _line_and_peak(previous)
    assert peak < 0.001
    assert first.omitted_sentences == {207: [sid]}
    assert f"chapter 207: fallback silence for sentence IDs {sid}" in format_summary(first)
    private = json.loads((first.work_dir / "render/text/ch207.json").read_bytes())
    assert private["fallback_silence_ms"] == {str(sid): PAUSE_SENTENCE_MS}
    assert "fallback_silence_ms" not in json.loads((previous / "text/ch007.json").read_bytes())
    saved = {p: _sha(p) for p in previous.rglob("*") if p.is_file()}
    plan = plan_build(source, work_root=tmp_path / "work", chapters="201-220", engine=FakeEngine())
    assert (plan.to_render_chapters, plan.cached_chapters) == (1, 19)
    with pytest.raises(BuildError, match="chapter 207 failed"):
        run_build(source, out_dir=previous, engine=FailingEngine(), strict=True, **options)

    final = tmp_path / "final"
    engine = FakeEngine()
    retry = run_build(source, out_dir=final, engine=engine, strict=True, **options)
    assert (retry.rendered, retry.skipped) == (1, 19)
    assert [text for text, _, _ in engine.calls] == [FAIL_MARKER]
    assert retry.omitted_sentences == {}
    restored_sid, peak = _line_and_peak(final)
    assert restored_sid == sid
    assert peak > 0.01
    assert validate_bundle(final).ok
    assert {p: _sha(p) for p in previous.rglob("*") if p.is_file()} == saved
    manifest = json.loads((final / "manifest.json").read_bytes())
    assert [c["source_index"] for c in manifest["chapters"]] == list(range(201, 221))
    render = first.work_dir / "render/audio"
    assert sorted(p.name for p in render.glob("*.mp3")) == [f"ch{i}.mp3" for i in range(201, 221)]
