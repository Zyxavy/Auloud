"""P12 two-process cache benchmark. Wall time includes startup, IPC and shutdown."""

import argparse
import json
import os
import subprocess
import sys
from pathlib import Path
from tempfile import TemporaryDirectory
from time import perf_counter

import numpy as np

SCRIBE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIBE))

from bundle.writer import VOICE_PITCH  # noqa: E402
from manifest import write_manifest  # noqa: E402
from tts import packed_cache  # noqa: E402
from tts.cache import _decode_flac, cache_key, cache_path  # noqa: E402

BINARY = SCRIBE.parent / "scribe-rs/target/release/scribe-orchestrator.exe"
BATCH = 32
VOICE = "af_heart"


class Tone:
    sample_rate = 24000
    engine_version = "p12-tone-v1"

    def synth(self, text, voice, speed):
        frequency = 180 + int(text.split()[-1])
        phase = np.arange(self.sample_rate) * (2 * np.pi * frequency / self.sample_rate)
        return (0.25 * np.sin(phase)).astype(np.float32)


def worker_main():
    import tts.engine
    import worker

    tts.engine.create_engine = lambda **kwargs: Tone()
    send = worker._write_frame

    def record(frame):
        if frame["type"] == "batch_done":
            with Path(f"{os.getpid()}.jsonl").open("a", encoding="utf-8") as log:
                print(json.dumps([item["cache_key"] for item in frame["results"]]), file=log)
        send(frame)

    worker._write_frame = record
    return worker.main()


def check_cache(cache, expected, packed):
    loose = {path.stem for path in cache.glob("*.flac")}
    if packed:
        if loose or {row[0] for row in packed_cache.entries(cache)} != set(expected):
            raise RuntimeError("Packed cache lost entries or fell back to loose files")
    elif loose != set(expected):
        raise RuntimeError("Loose cache keys differ from manifest")
    engine = Tone()
    for key, text in expected.items():
        data = packed_cache.read(cache, key) if packed else cache_path(cache, key).read_bytes()
        actual = _decode_flac(data, engine.sample_rate)
        np.testing.assert_allclose(actual, engine.synth(text, VOICE, 1.0), atol=1 / 32768, rtol=0)


def phase_run(root, manifest, expected, fmt, warm):
    stage = root / ("warm" if warm else "cold")
    stage.mkdir()
    (stage / "worker.py").write_text(
        f"import sys\nsys.path.insert(0, {str(SCRIBE)!r})\n"
        "from dev.bench_p12_workers import worker_main\nraise SystemExit(worker_main())\n",
        encoding="utf-8",
    )
    env = dict(os.environ, SCRIBE_DISPATCH="fixed")
    env.pop("SCRIBE_CACHE_FORMAT", None)
    if fmt == "sqlite16":
        env["SCRIBE_CACHE_FORMAT"] = fmt
    results = stage / "results.json"
    cmd = [
        BINARY,
        "--manifest",
        manifest,
        "--workers",
        "2",
        "--batch-size",
        str(BATCH),
        "--python",
        sys.executable,
        "--worker-dir",
        stage,
        "--results",
        results,
        "--log-level",
        "warn",
    ]
    start = perf_counter()
    subprocess.run(cmd, check=True, env=env, stdout=subprocess.PIPE, timeout=180)
    seconds = perf_counter() - start
    items = json.loads(results.read_text(encoding="utf-8"))["chapters"][0]["results"]
    keys = sorted(expected)
    if sorted(item["cache_key"] for item in items) != keys:
        raise RuntimeError("Orchestrator returned missing, duplicate or unexpected keys")
    hits = sum(item["cache_hit"] for item in items)
    if hits != (len(keys) if warm else 0):
        raise RuntimeError(f"Unexpected cache hits: {hits}")
    workers = {}
    completed = []
    for log in stage.glob("*.jsonl"):
        frames = [json.loads(line) for line in log.read_text(encoding="utf-8").splitlines()]
        workers[log.stem] = len(frames)
        for frame in frames:
            if len(frame) != BATCH:
                raise RuntimeError("Incomplete worker frame")
            completed.extend(frame)
    if len(workers) != 2 or sorted(completed) != keys:
        raise RuntimeError("Expected two worker PIDs covering every key exactly once")
    check_cache(root / "cache", expected, fmt == "sqlite16")
    return dict(wall_s=seconds, frames_by_pid=workers, hits=hits, verified=len(keys))


def check_rollback(cache, expected):
    # Interrupt executemany after its first replacement, before store can commit.
    child = """
import os, sys
from pathlib import Path
from tts import packed_cache
def interrupted():
    yield sys.argv[2], b'incomplete'
    os._exit(73)
packed_cache.store(Path(sys.argv[1]), interrupted())
"""
    proc = subprocess.run(
        [sys.executable, "-c", child, cache, next(iter(expected))], cwd=SCRIBE, timeout=30
    )
    if proc.returncode != 73:
        raise RuntimeError("Child did not exit inside the transaction")
    check_cache(cache, expected, True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    sentences = [
        dict(sid=i, text=f"Test sentence {i}", voice=VOICE, speed=1.0) for i in range(8 * BATCH)
    ]
    expected = {
        cache_key(s["text"], VOICE, 1.0, VOICE_PITCH, Tone.engine_version): s["text"]
        for s in sentences
    }
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with args.out.open("w", encoding="utf-8") as output:
        for pair in range(1, 6):
            formats = ("loose", "sqlite16")
            for fmt in formats if pair % 2 else formats[::-1]:
                with TemporaryDirectory() as tmp:
                    root = Path(tmp).resolve()
                    cache = root / "cache"
                    cache.mkdir()
                    manifest = write_manifest(
                        root / "manifest.json",
                        book_id="p12",
                        models_dir=tmp,
                        device="cpu",
                        cache_dir=str(cache),
                        batch_size=BATCH,
                        workers=2,
                        chapters=[dict(index=0, title="Synthetic", sentences=sentences)],
                    )
                    row = dict(pair=pair, format=fmt, engine=Tone.engine_version, batch_size=BATCH)
                    row["cold"] = phase_run(root, manifest, expected, fmt, False)
                    row["warm"] = phase_run(root, manifest, expected, fmt, True)
                    if fmt == "sqlite16":
                        check_rollback(cache, expected)
                        row["rollback_verified"] = True
                    print(json.dumps(row), file=output, flush=True)


if __name__ == "__main__":
    main()
