import json

import pytest

from dev import bench_range
from dev.bench_range import check_export, edit, uneven_dialogue
from dev.range_report import report, stages, summarize


def test_edit_changes_one_sentence_in_the_overlap(tmp_path):
    chapters = [
        {"blocks": [{}, {"sentences": [{"text": "One. "}, {"text": "Two."}]}]} for _ in range(231)
    ]
    script = tmp_path / "script.json"
    script.write_text(json.dumps({"chapters": chapters}))
    edit(script)
    after = json.loads(script.read_bytes())["chapters"]
    assert [
        i for i, pair in enumerate(zip(chapters, after, strict=True), 1) if pair[0] != pair[1]
    ] == [215]
    before, after = [items[214]["blocks"][1]["sentences"] for items in (chapters, after)]
    assert before[0] != after[0]
    assert before[1:] == after[1:]


def test_report_rejects_missing_trials(tmp_path):
    (tmp_path / "input.json").write_text(json.dumps({"expected": ["1-cpu-1/cold.json"]}))
    with pytest.raises(ValueError, match="Incomplete"):
        report(tmp_path)


def test_poll_retries_a_locked_job_file_but_surfaces_job_failure(tmp_path, monkeypatch):
    replies = iter([PermissionError(), {"state": "done"}, {"state": "failed"}])

    def read(path):
        reply = next(replies)
        if isinstance(reply, Exception):
            raise reply
        return reply

    monkeypatch.setattr(bench_range, "read", read)
    assert bench_range.wait_for(lambda: bench_range.reached(tmp_path, "done"), timeout=2)
    with pytest.raises(RuntimeError, match="reached failed"):
        bench_range.reached(tmp_path, "done")


def test_export_compares_source_order_and_keeps_millisecond_boundaries(tmp_path):
    script = tmp_path / "script.json"
    sentences = [
        dict(sid=1, text="One.", start_ms=0, end_ms=800),
        dict(sid=2, text="Two.", start_ms=900, end_ms=1100),
    ]
    chapter = {"blocks": [{"sentences": sentences}]}
    script.write_text(json.dumps({"chapters": [{}, chapter]}))
    info = [{"source_index": 2, "text": "ch001.json"}]
    path = tmp_path / "ch001.json"
    path.write_text(json.dumps(chapter))
    assert check_export(tmp_path, info, script)[1] == [0, 800, 900, 1100]
    sentences.reverse()
    path.write_text(json.dumps(chapter))
    with pytest.raises(ValueError, match="sentences differ"):
        check_export(tmp_path, info, script)


def test_dialogue_alternates_long_and_short_frames_without_changing_ids(tmp_path):
    chapters = [
        {"blocks": [{"sentences": [{"sid": 1, "text": "Heading"}, {"sid": 2, "text": "Original"}]}]}
        for _ in range(207)
    ]
    script = tmp_path / "script.json"
    script.write_text(json.dumps({"chapters": chapters}))
    uneven_dialogue(script)
    after = json.loads(script.read_bytes())["chapters"]
    assert after[:200] == chapters[:200] and after[206:] == chapters[206:]
    for i, chapter in enumerate(after[200:206]):
        heading, line = chapter["blocks"][0]["sentences"]
        assert heading == {"sid": 1, "text": "Heading"}
        assert line["sid"] == 2
        assert ("cabin" in line["text"]) == (i % 2 == 0)


def test_idle_includes_worker_that_exits_early_and_rejects_extra_work():
    result = dict(
        case="cold",
        device="auto",
        selected=[201, 202],
        dispatched=[201, 202],
        valid=True,
        audio_ms=24000,
        script_sha256="abc",
        backend=dict(engine="rust", workers=2, threads=4),
        times=dict(start=10, export=15, end=16),
    )
    rows = [
        dict(name="frame", pid=1, start=10, end=14),
        dict(name="frame", pid=2, start=11, end=12),
        dict(name="validated", start=14, end=14, chapter=201, audio_ms=12000, reused=False),
        dict(name="validated", start=14, end=14, chapter=202, audio_ms=12000, reused=False),
        dict(name="counts", start=15, end=15, hits=51, misses=1, omitted=0),
    ]
    samples = [(9, 2**30, 12), (12, 2**20, 3), (17, 2**30, 12)]
    assert summarize(result, rows, samples)["idle_worker_s"] == 3
    result["backend"]["workers"] = 4
    signals = [dict(name="chapter_ready", chapter=i, start=14, end=14) for i in (201, 202)]
    assert summarize(result, rows + signals, samples)["idle_worker_s"] == 3
    with pytest.raises(ValueError, match="Dispatched"):
        summarize(dict(result, dispatched=[201, 202, 203]), rows, samples)
    with pytest.raises(ValueError, match="one worker frame"):
        summarize(result, rows[1:], samples)
    with pytest.raises(ValueError, match="outside"):
        summarize(result, rows + [dict(name="encode", chapter=200, start=12, end=13)], samples)


def test_overlapping_assembly_excludes_only_its_own_callbacks():
    def span(name, thread, start, end):
        return dict(name=name, pid=10, thread=thread, chapter=thread, start=start, end=end)

    rows = [
        span("assembly", 1, 1, 10),
        span("sentence", 1, 2, 8),
        span("synthesis", 1, 3, 7),
        span("assembly", 2, 3, 11),
        span("sentence", 2, 4, 6),
        span("synthesis", 2, 4, 6),
        span("queued", 1, 0, 0),
        span("started", 1, 1, 1),
    ]
    result = stages(rows)
    assert result["assembly"] == [7, 9]
    assert result["synthesis"] == [4, 6]
    assert result["queue"] == [1, 1]


def test_pipeline_distinguishes_first_selected_from_first_completed():
    result = dict(
        case="cold",
        device="auto",
        selected=[201, 202],
        valid=True,
        audio_ms=24000,
        script_sha256="abc",
        backend=dict(engine="rust", workers=2, threads=4),
        times=dict(start=10, export=15, end=16),
        peak_rms_dbfs=[[-1, -12], [-2, -13]],
    )
    rows = [
        dict(name="frame", pid=1, start=10, end=11),
        dict(name="frame", pid=2, start=10, end=12),
        dict(name="synthesis", start=11, end=11.5),
        dict(name="chapter_ready", start=11, end=11, chapter=202),
        dict(name="validated", start=11.1, end=11.1, chapter=202, audio_ms=12000, reused=False),
        dict(name="chapter_ready", start=12, end=12, chapter=201),
        dict(name="validated", start=13, end=13, chapter=201, audio_ms=12000, reused=False),
        dict(name="counts", start=15, end=15, hits=51, misses=1, omitted=0),
    ]
    metrics = summarize(result, rows, [(9, 1, 2), (12, 1, 2), (17, 1, 2)])
    assert metrics["ready"] == [201, 202]
    assert metrics["first_s"] == 1.1
    assert metrics["first_selected_s"] == 3
    assert metrics["synthesis_after_first_s"] == -1.5
    assert metrics["peak_rms_dbfs"] == result["peak_rms_dbfs"]


def test_resume_keeps_prior_synthesis_separate_and_uses_selected_audio():
    result = dict(
        case="pause",
        device="cpu",
        selected=[201],
        valid=True,
        audio_ms=12000,
        script_sha256="abc",
        backend=dict(engine="python", workers=4, threads=1),
        times=dict(start=10, pause=11, paused=12, resume=13, export=15, end=16),
    )
    rows = [
        dict(name="synthesis", start=10, end=11),
        dict(name="validated", start=11, end=11, chapter=201, audio_ms=12000, reused=False),
        dict(name="validated", start=14, end=14, chapter=201, audio_ms=12000, reused=True),
        dict(name="counts", start=15, end=15, hits=0, misses=0, omitted=0),
    ]
    samples = [(9, 2**30, 12), (12, 2**20, 3), (17, 2**30, 12)]
    metrics = summarize(result, rows, samples)
    assert metrics["first_s"] == 1
    assert metrics["wall_s"] == 6
    assert metrics["selected_x"] == 2
    assert metrics["reused"] == [201]
    assert metrics["prior_calls"] == 1
    assert metrics["misses"] == 0
    assert metrics["ram_mib"] == 1
    assert metrics["vram_mib"] == 3
    rows[-1]["omitted"] = 1
    with pytest.raises(ValueError, match="disagree"):
        summarize(result, rows, samples)
