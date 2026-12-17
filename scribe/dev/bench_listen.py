"""Measure private playback through the helper while a real build child runs."""

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
from time import perf_counter, sleep

from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from bundle.validate import validate_bundle
from ui.app import create_app


def run(src, dest, mode):
    old = next((src / ".scribe").glob("*/script.json")).parent
    work = dest / ".scribe" / old.name
    dest.mkdir(parents=True)
    shutil.copyfile(src / "book.epub", dest / "book.epub")
    shutil.copytree(old / "cache", work / "cache")
    for name in ("script.json", "cast.yaml"):
        shutil.copyfile(old / name, work / name)
    (dest / "models").mkdir()
    for model in (src / "models").iterdir():
        if model.is_file():
            os.link(model, dest / "models" / model.name)
    headers = {"host": "127.0.0.1:8137", "X-Auloud-Token": "benchmark"}
    selection = dict(chapters="201-220", device="cpu", mode=mode)
    if mode == "continue":
        selection["position"] = 217
    os.environ["SCRIBE_RANGE_TRACE"] = str(dest)
    with TestClient(create_app(dest, token="benchmark"), headers=headers) as client:
        start = perf_counter()
        reply = client.post(f"/api/books/{old.name}/build", json=selection)
        assert reply.status_code == 202, reply.text
        job = "/api/jobs/" + reply.json()["job_id"]
        first = None
        while perf_counter() - start < 240:
            status = client.get(job).json()
            rows = client.get(job + "/chapters").json()["chapters"]
            if rows:
                assert sorted(r["chapter"] for r in rows) == list(range(201, 221))
            ready = [r["chapter"] for r in rows if r["state"] == "ready"]
            if ready and first is None:
                target = ready[0]
                assert status["state"] == "running" and len(ready) < 20
                assert not list((dest / "bundles").glob("*/manifest.json"))
                if mode != "throughput":
                    assert target == selection.get("position", 201)
                request = perf_counter()
                response = client.post(f"{job}/chapters/{target}/listen")
                served = perf_counter() - request
                assert response.status_code == 200
                decoded = subprocess.run(
                    [
                        "ffmpeg",
                        "-loglevel",
                        "error",
                        "-i",
                        "pipe:0",
                        "-t",
                        "1",
                        "-f",
                        "s16le",
                        "pipe:1",
                    ],
                    input=response.content,
                    stdout=subprocess.PIPE,
                    check=True,
                )
                assert len(decoded.stdout) >= 48000
                first = perf_counter() - start
                assert client.post(job + "/chapters/221/listen").status_code == 409
            if status["state"] != "running" and status["state"] != "queued":
                assert status["state"] == "done", status
                break
            sleep(0.05)
        total = perf_counter() - start
        assert first and len(ready) == 20 and status["state"] == "done"
    manifest = next((dest / "bundles").glob("*/manifest.json"))
    assert validate_bundle(manifest.parent).ok
    assert [c["source_index"] for c in json.loads(manifest.read_bytes())["chapters"]] == list(
        range(201, 221)
    )
    spans = [
        json.loads(line)
        for trace in dest.glob("*.jsonl")
        for line in trace.read_bytes().splitlines()
    ]
    assert len([s for s in spans if s["name"] == "speech_check"]) == 520
    assert not any(s["name"] == "synthesis" for s in spans)
    assert all(201 <= s["chapter"] <= 220 for s in spans if "chapter" in s)
    print(
        json.dumps(
            dict(mode=mode, chapter=target, first_s=first, fetch_ms=served * 1000, export_s=total)
        ),
        flush=True,
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("workspace", type=Path)
    parser.add_argument("out", type=Path)
    args = parser.parse_args()
    for mode in ("listen", "continue", "throughput"):
        run(args.workspace.resolve(), args.out.resolve() / mode, mode)
