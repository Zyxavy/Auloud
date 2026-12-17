# SPDX-License-Identifier: AGPL-3.0-or-later

import io
import json
import os
import struct
import sys
from types import SimpleNamespace

import worker
from test_build import FakeEngine


def test_worker_trace_distinguishes_cold_and_warm_clauses(tmp_path, monkeypatch):
    monkeypatch.setenv("SCRIBE_RANGE_TRACE", str(tmp_path))
    monkeypatch.setattr("tts.engine.create_engine", lambda **kwargs: FakeEngine())
    sentence = "private " * 125 + "line, final clause."
    batch = {
        "type": "synth_batch",
        "batch_id": "private-batch",
        "items": [{"text": sentence, "voice": "af_test"}],
    }
    requests = io.BytesIO()
    replies = io.BytesIO()
    hello = {"type": "hello", "protocol_version": 1}
    for frame in (hello, batch, batch, {"type": "shutdown"}):
        data = json.dumps(frame).encode()
        requests.write(struct.pack("<I", len(data)) + data)
    requests.seek(0)
    with monkeypatch.context() as streams:
        streams.setattr(sys, "stdin", SimpleNamespace(buffer=requests))
        streams.setattr(sys, "stdout", SimpleNamespace(buffer=replies))
        streams.setattr(worker, "_REAL_STDOUT", None)
        assert worker.main(["--threads", "2", "--cache-dir", str(tmp_path)]) == 0

    replies.seek(0)
    responses = []
    while header := replies.read(4):
        responses.append(json.loads(replies.read(struct.unpack("<I", header)[0])))
    assert [r["type"] for r in responses] == ["ready", "batch_done", "batch_done"]
    assert [r["results"][0]["cache_hit"] for r in responses[1:]] == [False, True]

    trace = (tmp_path / f"{os.getpid()}.jsonl").read_text(encoding="utf-8")
    assert "private" not in trace
    spans = [json.loads(line) for line in trace.splitlines()]
    cold, warm = [s for s in spans if s["name"] == "frame"]
    assert sum(s["name"] == "model" for s in spans) == 1
    assert sum(s["name"] == "idle" for s in spans) == 3
    for frame, stages in [
        (cold, ["cache_read", "synthesis", "cache_write"]),
        (warm, ["cache_read"]),
    ]:
        work = [
            s
            for s in spans
            if s["name"] in {"cache_read", "synthesis", "cache_write"}
            and frame["start"] <= s["start"] <= s["end"] <= frame["end"]
        ]
        assert [s["name"] for s in work] == stages * 2
        assert all(a["end"] <= b["start"] for a, b in zip(work, work[1:]))
