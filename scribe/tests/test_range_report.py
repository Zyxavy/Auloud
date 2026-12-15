import json

import pytest

from dev.bench_range import edit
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
