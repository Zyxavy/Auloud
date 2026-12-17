# SPDX-License-Identifier: AGPL-3.0-or-later

import json
from pathlib import Path

import pytest

from build import run_build
from test_build import FAIL_MARKER, SENTENCE, FakeEngine, FailingEngine, _make_epub, _needs_ffmpeg


def _records(directory: Path) -> list[dict]:
    text = "".join(p.read_text(encoding="utf-8") for p in directory.glob("*.jsonl"))
    assert all(private not in text for private in ("Secret", SENTENCE, FAIL_MARKER))
    return [json.loads(line) for line in text.splitlines()]


def test_range_trace_cold_then_warm(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["First", "Secret second", "Secret third"])
    for reuse in (False, True):
        directory = tmp_path / ("warm" if reuse else "cold")
        directory.mkdir()
        monkeypatch.setenv("SCRIBE_RANGE_TRACE", str(directory))
        result = run_build(
            source,
            work_root=tmp_path / "work",
            out_dir=tmp_path / "out",
            chapters="2-3",
            engine=FakeEngine(),
            orchestration="rust" if reuse else "python",
            workers=2,
            show_progress=False,
        )
        rows = _records(directory)
        chapters = [r for r in rows if r["name"] == "validated"]
        assert sorted(r["chapter"] for r in chapters) == [2, 3]
        assert all(r["reused"] is reuse for r in chapters)
        assert sum(r["audio_ms"] for r in chapters) == result.total_audio_ms
        (counts,) = [r for r in rows if r["name"] == "counts"]
        assert counts["omitted"] == 0
        assert counts["misses"] == result.cache_misses
        assert counts["hits"] == result.cache_hits
        for chapter in chapters:
            events = {r["name"]: r for r in rows if r.get("chapter") == chapter["chapter"]}
            assert events["queued"]["end"] <= events["started"]["start"]
            if reuse:
                assert "encode" not in events
                assert "rust" not in {r["name"] for r in rows}
            else:
                assert events["assembly"]["start"] <= events["sentence"]["start"]
                assert events["sentence"]["end"] <= events["assembly"]["end"]
                assert events["encode"]["end"] <= chapter["start"]


def test_fallback_silence_is_never_a_validated_chapter(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["Secret chapter"], marker_chapter=1)
    monkeypatch.setenv("SCRIBE_RANGE_TRACE", str(tmp_path))
    run_build(
        source,
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        engine=FailingEngine(),
        show_progress=False,
    )
    rows = _records(tmp_path)
    assert all(r["name"] != "validated" for r in rows)
    assert [r["omitted"] for r in rows if r["name"] == "counts"] == [1]
