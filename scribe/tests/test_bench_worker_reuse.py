# SPDX-License-Identifier: AGPL-3.0-or-later
"""Real worker framing and FLAC cache, with a deterministic stand-in for Kokoro."""

import json
from types import SimpleNamespace

import numpy as np
import pytest
import soundfile as sf

from dev import bench_worker_reuse as bench


FAKE_ENGINE = """
import json, os, sys
from pathlib import Path
from types import SimpleNamespace
import numpy as np
import tts.engine
import worker

class Engine:
    sample_rate = 24000
    engine_version = "fake"

    def __init__(self):
        self._kokoro = SimpleNamespace(sess=self, tokenizer=SimpleNamespace(phonemize=str.lower))

    def get_providers(self):
        return ["CPUExecutionProvider"]

    def run(self, text, voice):
        if text == "crash":
            os._exit(7)
        return np.full(2400, 0.25 if voice == "af_heart" else 0.5, dtype=np.float32)

    def synth(self, text, voice, speed):
        return self.run(self._kokoro.tokenizer.phonemize(text), voice)

cache = Path(sys.argv[sys.argv.index("--cache-dir") + 1])
read = worker._read_frame
def record():
    frame = read()
    if frame is not None:
        with (cache / "received.jsonl").open("a") as log:
            log.write(json.dumps(frame) + "\\n")
    return frame

worker._read_frame = record
worker._providers = lambda: ["CUDAExecutionProvider", "CPUExecutionProvider"]
tts.engine.create_engine = lambda **kwargs: Engine()
"""


@pytest.fixture(autouse=True)
def no_inference(monkeypatch):
    monkeypatch.setattr(bench, "CHILD", FAKE_ENGINE + bench.CHILD)
    monkeypatch.setattr(bench, "DeferredKokoro", lambda *_: SimpleNamespace(engine_version="fake"))


def received(cache):
    lines = (cache / "received.jsonl").read_text().splitlines()
    return [json.loads(line)["type"] for line in lines]


def test_paired_run_restarts_or_reuses_only_on_real_misses(tmp_path):
    output = tmp_path / "run"
    bench.run(tmp_path, "cpu", output, pairs=2, idle_seconds=0.25)
    pairs = json.loads((output / "measurements.json").read_text())["pairs"]
    assert [list(pair) for pair in pairs] == [["restart", "reuse"], ["reuse", "restart"]]
    for number, pair in enumerate(pairs, 1):
        for side, trial in pair.items():
            cold, warm, edit = (trial["phases"][name] for name in ("cold", "warm", "edit"))
            assert [cold["calls"], warm["calls"], edit["calls"]] == [4, 0, 1]
            assert [cold["hits"], warm["hits"], edit["hits"]] == [0, 4, 3]
            assert len(cold["pronunciations"]) == 4
            assert edit["pronunciations"] == [[bench.LINES[-1], bench.LINES[-1].lower()]]
            assert cold["startup_s"] > 0
            assert warm["startup_s"] == warm["request_s"] == warm["inference_s"] == 0
            assert edit["total_s"] >= edit["request_s"] >= edit["inference_s"] > 0
            assert edit["providers"] == ["CPUExecutionProvider"]
            assert warm["sentences"] == cold["sentences"]
            assert warm["sentences"][:-1] == edit["sentences"][:-1]
            for field in ("cache_key", "pcm_sha256"):
                assert warm["sentences"][-1][field] != edit["sentences"][-1][field]
            assert edit["sentences"][-1]["duration_ms"] == 100
            log = received(output / f"pair-{number}-{side}")
            if side == "restart":
                assert log == ["hello", "synth_batch", "shutdown"] * 2
                assert edit["startup_s"] > 0 and edit["shutdown_s"] > 0
                assert trial["idle_rss_mib"] == 0
            else:
                assert log == ["hello", "synth_batch", "synth_batch", "hello", "shutdown"]
                assert edit["pid"] == cold["pid"]
                assert edit["startup_s"] == edit["shutdown_s"] == 0
                assert trial["idle_rss_mib"] > 0
                assert trial["eviction"]["idle_s"] >= 0.24
                assert trial["eviction"]["shutdown_s"] > 0
        assert (
            pair["restart"]["phases"]["edit"]["sentences"]
            == (pair["reuse"]["phases"]["edit"]["sentences"])
        )
    with pytest.raises(FileExistsError):
        bench.run(tmp_path, "cpu", output, pairs=1)


def test_available_cuda_does_not_prove_session_provider(tmp_path):
    child = bench.Worker(tmp_path, "cuda", tmp_path, "fake", 0)
    with pytest.raises(RuntimeError, match="provider"):
        child.batch("cold", [dict(index=0, text="Hello", voice="af_heart")])
    assert received(tmp_path) == ["hello"]


def test_next_request_can_restart_after_eviction_and_worker_death(tmp_path):
    child = bench.Worker(tmp_path, "cpu", tmp_path, "fake", 0.05)
    item = dict(index=0, text="Hello", voice="af_heart")
    try:
        child.batch("cold", [item])
        child.wait_evicted()
        assert received(tmp_path) == ["hello", "synth_batch", "hello", "shutdown"]
        with pytest.raises(RuntimeError, match="pipe"):
            child.batch("bad", [dict(item, text="crash")])
        reply, startup, _ = child.batch("recovery", [dict(item, text="Recovered")])
        assert startup > 0 and reply["calls"] == 1
    finally:
        child.close()
    assert received(tmp_path)[4:] == ["hello", "synth_batch", "hello", "synth_batch", "shutdown"]
    assert len(list(tmp_path.glob("*.flac"))) == 2


def test_parity_requires_pcm_and_matching_miss_metadata(tmp_path):
    path = tmp_path / "key.flac"
    result = dict(
        cache_key="key", cache_hit=False, audio_path=str(path), sample_rate=24000, duration_ms=100
    )
    sf.write(path, np.full(2400, 0.5), 24000, subtype="PCM_24")
    first = bench.signatures(tmp_path, ["key"], {0: result})
    sf.write(path, np.full(2400, 0.25), 24000, subtype="PCM_24")
    assert first != bench.signatures(tmp_path, ["key"], {0: result})
    for bad in (dict(cache_hit=True), dict(cache_key="wrong"), dict(duration_ms=99)):
        with pytest.raises(RuntimeError, match="miss"):
            bench.signatures(tmp_path, ["key"], {0: result | bad})
    sf.write(path, np.zeros(2400), 24000, subtype="PCM_24")
    with pytest.raises(RuntimeError, match="silent"):
        bench.signatures(tmp_path, ["key"], {})


def test_parallel_inference_counts_wall_time_once():
    assert bench.busy_seconds([(2, 4), (1, 3), (1, 2), (5, 6)]) == 4


def test_failed_parity_preserves_all_pairs(tmp_path, monkeypatch):
    def trial(models, device, cache, version, timeout, delay):
        row = {"sentences": [cache.name], "total_s": 1}
        return {"phases": dict.fromkeys(("cold", "warm", "edit"), row)}

    monkeypatch.setattr(bench, "trial", trial)
    output = tmp_path / "failed"
    with pytest.raises(RuntimeError, match="parity"):
        bench.run(tmp_path, "cpu", output, pairs=2)
    report = json.loads((output / "measurements.json").read_text())
    assert len(report["pairs"]) == 2
    assert len(report["parity_failures"]) == 6
