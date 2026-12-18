import json

import pytest

from dev.range_report import summarize
from dev.worker_ranges import chapter_audio, edit_gap


def test_edit_gap_uses_last_synthesis_and_excludes_validation_from_publication():
    overlap = {"times": {"start": 10, "export": 18, "end": 21}}
    edit = {"times": {"start": 25}}
    events = [
        {"name": "synthesis", "start": 11, "end": 15},
        {"name": "synthesis", "start": 12, "end": 14},
        {"name": "validated", "start": 16, "end": 17},
        {"name": "synthesis", "start": 26, "end": 27},
    ]
    assert edit_gap(overlap, edit, events) == {"synth_to_export_s": 3, "synth_to_edit_click_s": 10}
    with pytest.raises(ValueError):
        edit_gap(overlap, {"times": {"start": 19}}, events)


def test_decoded_audio_follows_source_chapter_across_renumbered_ranges(tmp_path, monkeypatch):
    bundle = tmp_path / "bundles" / "id"
    bundle.mkdir(parents=True)
    chapters = [
        {"source_index": 211, "audio": "ch001.mp3"},
        {"source_index": 215, "audio": "ch005.mp3"},
    ]
    (bundle / "manifest.json").write_text(json.dumps({"chapters": chapters}))

    def decode(args, *, timeout):
        assert timeout > 0
        assert args[args.index("-i") + 1] == bundle / "ch005.mp3"
        return b"\x01\x00" * 10

    monkeypatch.setattr("dev.worker_ranges.subprocess.check_output", decode)
    result = {"bundle_id": "id"}
    assert chapter_audio(tmp_path, result, "ffmpeg")["samples"] == 10
    monkeypatch.setattr(
        "dev.worker_ranges.subprocess.check_output", lambda args, timeout: b"\x00\x00"
    )
    with pytest.raises(ValueError, match="silent"):
        chapter_audio(tmp_path, result, "ffmpeg")


def test_resume_dispatch_excludes_chapters_with_cached_speech():
    result = dict(
        case="pause",
        device="auto",
        selected=[201, 202],
        dispatched=[202],
        requests=1,
        valid=True,
        audio_ms=2000,
        script_sha256="abc",
        backend=dict(engine="rust", workers=2, threads=4),
        times=dict(start=1, pause=2, paused=3, resume=4, export=8, end=9),
    )
    rows = [
        dict(name="frame", pid=1, start=1, end=2),
        dict(name="frame", pid=2, start=4, end=5),
        dict(name="validated", start=5, end=6, chapter=201, audio_ms=1000, reused=False),
        dict(name="validated", start=6, end=7, chapter=202, audio_ms=1000, reused=False),
        dict(name="counts", start=7, end=8, hits=51, misses=1, omitted=0),
    ]
    samples = [(1, 1000, 1), (9, 1000, 1)]
    assert summarize(result, rows, samples)["rebuilt"] == [201, 202]
    for invalid in (dict(dispatched=[203]), dict(dispatched=[]), dict(requests=2)):
        with pytest.raises(ValueError):
            summarize(result | invalid, rows, samples)
