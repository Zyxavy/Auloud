# SPDX-License-Identifier: AGPL-3.0-or-later
"""Compare restarting one Kokoro worker with retaining it for one edit.

From scribe/ run .venv/Scripts/python dev/bench_worker_reuse.py --models models
--device cpu --output out-cpu. Repeat with cuda and a fresh output directory.
Use --pairs 1 for a smoke test. Both sides run the same four sentences.

total_s includes cache planning and synchronous shutdown. through_result_s stops
at the reply. Neither includes parity checks, GPU sampling or idle eviction.
inference_s is wall time inside session.run, counting overlapping calls once.
GPU readings cover the whole device and may include other applications.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import struct
import subprocess
import sys
import threading
from pathlib import Path
from statistics import median
from time import perf_counter, sleep

SCRIBE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIBE))

import worker  # noqa: E402
from tts.base import SAMPLE_RATE  # noqa: E402
from tts.cache import cache_key, cache_path, cached_audio  # noqa: E402
from tts.kokoro import DeferredKokoro  # noqa: E402

CHILD = "from dev.bench_worker_reuse import worker_main; raise SystemExit(worker_main())"
PROVIDER = {"cpu": "CPUExecutionProvider", "cuda": "CUDAExecutionProvider"}
LINES = (
    "The clock struck nine.",
    "A red kite drifted over the station roof.",
    "Did you leave the tickets in the kitchen?",
    "I checked the side pocket again and found them under a folded map.",
)


def busy_seconds(intervals):
    end = total = 0.0
    for start, stop in sorted(intervals):
        total += max(0.0, stop - max(start, end))
        end = max(end, stop)
    return total


def worker_main():
    """Attach diagnostics only in this child. Stock ready lists available providers."""
    import tts.engine

    create = tts.engine.create_engine
    write = worker._write_frame

    def instrument(**kwargs):
        engine = create(**kwargs)
        session = engine._kokoro.sess
        run = session.run
        calls = []
        phonemize = engine._kokoro.tokenizer.phonemize
        pronunciations = []

        def capture(text, *args, **kwargs):
            phones = phonemize(text, *args, **kwargs)
            pronunciations.append((text, phones))
            return phones

        def timed(*args, **kwargs):
            start = perf_counter()
            result = run(*args, **kwargs)
            calls.append((start, perf_counter()))
            return result

        def report(frame):
            frame.update(pid=os.getpid(), session_providers=session.get_providers())
            if sys.platform == "linux":
                pages = int(Path("/proc/self/statm").read_text().split()[1])
                frame["rss_mib"] = pages * os.sysconf("SC_PAGE_SIZE") // 2**20
            else:
                frame["rss_mib"] = frame.get("rss_mb") or worker._rss_mb()
            if frame["type"] == "batch_done":
                frame.update(
                    inference_s=busy_seconds(calls),
                    calls=len(calls),
                    pronunciations=sorted(pronunciations),
                )
                pronunciations.clear()
                calls.clear()
            write(frame)

        engine._kokoro.tokenizer.phonemize = capture
        session.run = timed
        worker._write_frame = report
        return engine

    tts.engine.create_engine = instrument
    return worker.main()


def send(proc, kind, mid, **fields):
    data = json.dumps(dict(v=1, type=kind, id=mid, **fields)).encode()
    proc.stdin.write(struct.pack("<I", len(data)) + data)
    proc.stdin.flush()


def terminate_worker(proc):
    # On Windows the venv launcher can own a second process holding the pipes.
    if os.name == "nt" and proc.poll() is None:
        subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"], stdout=subprocess.DEVNULL)
    if proc.poll() is None:
        proc.kill()


def exchange(proc, kind, mid, expected, timeout, **fields):
    watchdog = threading.Timer(timeout, terminate_worker, args=(proc,))
    watchdog.start()
    try:
        send(proc, kind, mid, **fields)
        header = proc.stdout.read(4)
        if len(header) != 4:
            raise RuntimeError(f"Worker closed the pipe during {kind}")
        (size,) = struct.unpack("<I", header)
        if not 0 < size <= worker.MAX_FRAME:
            raise RuntimeError(f"Invalid worker frame length {size}")
        data = proc.stdout.read(size)
        if len(data) != size:
            raise RuntimeError("Truncated worker frame")
        reply = json.loads(data)
        if (reply["v"], reply["id"], reply["type"]) != (1, mid, expected):
            raise RuntimeError(f"Unexpected worker reply {reply}")
        return reply
    finally:
        watchdog.cancel()


class Worker:
    """One child at a time. Join the idle timer before touching the child again."""

    def __init__(self, models, device, cache, version, idle_seconds):
        self.command = [
            sys.executable,
            "-c",
            CHILD,
            "--models-dir",
            str(models),
            "--cache-dir",
            str(cache),
            "--device",
            device,
            "--threads",
            "4",
        ]
        self.provider = PROVIDER[device]
        self.version = version
        self.idle_seconds = idle_seconds
        self.proc = self.timer = self.eviction_error = None
        self.eviction = None

    def _stop(self, graceful):
        proc, self.proc = self.proc, None
        if proc is None:
            return
        with proc:
            try:
                if graceful:
                    send(proc, "shutdown", "shutdown")
                    if proc.wait(timeout=15) != 0:
                        raise RuntimeError("Worker failed during shutdown")
                elif proc.poll() is None:
                    proc.stdin.close()
                    proc.wait(timeout=5)
            finally:
                if proc.poll() is None:
                    terminate_worker(proc)

    def _evict(self):
        try:
            idle = perf_counter() - self.last_reply
            try:
                sample = exchange(self.proc, "hello", "idle", "ready", 15, protocol_version=1)
            finally:
                start = perf_counter()
                self._stop(True)
            self.eviction = dict(
                idle_s=idle, shutdown_s=perf_counter() - start, rss_mib=sample["rss_mib"]
            )
        except Exception as exc:
            self.eviction_error = exc

    def _join_timer(self, cancel=True):
        if self.timer is not None:
            if cancel:
                self.timer.cancel()
            self.timer.join()
            self.timer = None
            if self.eviction_error:
                raise self.eviction_error

    def wait_evicted(self):
        self._join_timer(cancel=False)
        if self.proc is not None or self.eviction is None:
            raise RuntimeError("Idle eviction failed")
        return self.eviction

    def close(self):
        self._join_timer()
        self._stop(True)

    def batch(self, phase, items):
        self._join_timer()
        self.eviction = None
        startup = 0.0
        try:
            if self.proc is None:
                env = dict(os.environ, ONNX_PROVIDER=self.provider, AULOUD_IO_BINDING="0")
                env.pop("SCRIBE_RANGE_TRACE", None)
                start = perf_counter()
                self.proc = subprocess.Popen(
                    self.command, cwd=SCRIBE, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE
                )
                ready = exchange(self.proc, "hello", "hello", "ready", 300, protocol_version=1)
                startup = perf_counter() - start
                self.providers = ready["session_providers"]
                if self.providers[:1] != [self.provider] or ready["model_hash"] != self.version:
                    raise RuntimeError(f"Unexpected worker model or provider {ready}")
            start = perf_counter()
            reply = exchange(
                self.proc, "synth_batch", phase, "batch_done", 600, batch_id=phase, items=items
            )
            self.last_reply = perf_counter()
            if reply["batch_id"] != phase or reply["session_providers"] != self.providers:
                raise RuntimeError(f"Worker batch or provider changed {reply}")
            if len(reply["pronunciations"]) != len(items) or not all(
                phones for _, phones in reply["pronunciations"]
            ):
                raise RuntimeError("Expected one pronunciation per short sentence")
            if reply["calls"] < len(items) or reply["inference_s"] <= 0:
                raise RuntimeError("Missing ONNX inference")
            if self.idle_seconds:
                self.timer = threading.Timer(self.idle_seconds, self._evict)
                self.timer.start()
            return reply, startup, self.last_reply - start
        except BaseException:
            self._stop(False)
            raise


def gpu_mib():
    reading = subprocess.check_output(
        ["nvidia-smi", "--query-gpu=memory.used", "--format=csv,noheader,nounits"],
        text=True,
        timeout=5,
    )
    return [int(line) for line in reading.splitlines()]


def signatures(cache, keys, results):
    import soundfile as sf

    rows = []
    for index, key in enumerate(keys):
        path = cache_path(cache, key)
        with sf.SoundFile(path) as file:
            if (file.format, file.subtype, file.samplerate, file.channels) != (
                "FLAC",
                "PCM_24",
                SAMPLE_RATE,
                1,
            ):
                raise RuntimeError(f"Unexpected audio format in {path}")
            audio = file.read(dtype="int32")
            if len(audio) != file.frames or not audio.any():
                raise RuntimeError(f"Truncated or silent audio in {path}")
        duration = len(audio) * 1000 // SAMPLE_RATE
        if index in results:
            result = results[index]
            if (
                result["cache_hit"] is not False
                or result["cache_key"] != key
                or Path(result["audio_path"]) != path
                or result["sample_rate"] != SAMPLE_RATE
                or result["duration_ms"] != duration
            ):
                raise RuntimeError(f"Expected a matching cache miss for {key}, got {result}")
        rows.append(
            dict(
                cache_key=key,
                duration_ms=duration,
                pcm_sha256=hashlib.sha256(audio.tobytes()).hexdigest(),
            )
        )
    return rows


def trial(models, device, cache, version, idle_seconds, edit_delay):
    from bundle.writer import VOICE_PITCH

    cache.mkdir(parents=True)
    child = Worker(models, device, cache, version, idle_seconds)
    gpu = gpu_mib if device == "cuda" else lambda: None
    report = dict(gpu_before_mib=gpu(), phases={})
    original = [
        dict(index=i, text=text, voice="af_heart", speed=1.0) for i, text in enumerate(LINES)
    ]
    edited = [*original[:-1], dict(original[-1], voice="am_adam")]
    try:
        for phase, items, expected in (
            ("cold", original, list(range(len(original)))),
            ("warm", original, []),
            ("edit", edited, [len(edited) - 1]),
        ):
            if phase == "edit":
                sleep(edit_delay)
            start = perf_counter()
            keys = [
                cache_key(x["text"], x["voice"], x["speed"], VOICE_PITCH, version) for x in items
            ]
            misses = [i for i, key in enumerate(keys) if not cached_audio(cache, key, SAMPLE_RATE)]
            if misses != expected:
                raise RuntimeError(f"{phase} expected misses {expected}, got {misses}")
            row = dict(
                hits=len(items) - len(misses),
                misses=len(misses),
                pid=None,
                startup_s=0,
                request_s=0,
                inference_s=0,
                calls=0,
                shutdown_s=0,
            )
            results = {}
            if misses:
                reply, startup, request = child.batch(phase, [items[i] for i in misses])
                row.update(
                    startup_s=startup,
                    request_s=request,
                    pid=reply["pid"],
                    pronunciations=reply["pronunciations"],
                    providers=reply["session_providers"],
                    calls=reply["calls"],
                    inference_s=reply["inference_s"],
                    rss_mib=reply["rss_mib"],
                )
                if [r["index"] for r in reply["results"]] != misses:
                    raise RuntimeError("Worker changed sentence order or count")
                results = dict(zip(misses, reply["results"]))
            row["through_result_s"] = perf_counter() - start
            if misses and not idle_seconds:
                stop = perf_counter()
                child.close()
                row["shutdown_s"] = perf_counter() - stop
            row["total_s"] = perf_counter() - start
            row["sentences"] = signatures(cache, keys, results)
            report["phases"][phase] = row

        cold, warm, edit = report["phases"].values()
        if (
            cold["sentences"] != warm["sentences"]
            or warm["sentences"][:-1] != edit["sentences"][:-1]
        ):
            raise RuntimeError("Cached audio changed between phases")
        if idle_seconds and (edit["startup_s"] or cold["pid"] != edit["pid"]):
            raise RuntimeError("Worker was lost before the edit. Increase --idle-seconds.")
        report["gpu_idle_mib"] = gpu()
        report["idle_rss_mib"] = 0
        if idle_seconds:
            if child.proc is None:
                raise RuntimeError("Worker evicted during GPU sampling. Increase --idle-seconds.")
            report["eviction"] = child.wait_evicted()
            report["idle_rss_mib"] = report["eviction"]["rss_mib"]
            if not report["idle_rss_mib"]:
                raise RuntimeError("Could not sample the idle worker's resident memory")
        report["gpu_after_mib"] = gpu()
        return report
    finally:
        child.close()


def run(models, device, output, pairs=5, idle_seconds=2.0, edit_delay=0.0):
    version = DeferredKokoro(models, lambda: None).engine_version
    output.mkdir(parents=True)
    report = dict(
        python=sys.version.split()[0],
        model=version,
        device=device,
        workers=1,
        threads=4,
        idle_seconds=idle_seconds,
        edit_delay=edit_delay,
        lines=LINES,
        pairs=[],
        parity_failures=[],
    )
    for number in range(1, pairs + 1):
        pair = {}
        for side in ("restart", "reuse") if number % 2 else ("reuse", "restart"):
            cache = output / f"pair-{number}-{side}"
            timeout = idle_seconds if side == "reuse" else 0
            pair[side] = trial(models, device, cache, version, timeout, edit_delay)
            print(
                number, side, {k: v["total_s"] for k, v in pair[side]["phases"].items()}, flush=True
            )
        report["pairs"].append(pair)
        for phase in ("cold", "warm", "edit"):
            left, right = (pair[side]["phases"][phase] for side in ("restart", "reuse"))
            if (
                left["sentences"] != right["sentences"]
                or left.get("pronunciations") != right.get("pronunciations")
                or left.get("providers") != right.get("providers")
            ):
                report["parity_failures"].append(f"pair {number} {phase}")
        (output / "measurements.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    for side in ("restart", "reuse"):
        for phase in ("cold", "warm", "edit"):
            times = [p[side]["phases"][phase]["total_s"] for p in report["pairs"]]
            stats = dict(median=median(times), min=min(times), max=max(times))
            print(side, phase, "total_s", stats)
    if report["parity_failures"]:
        raise RuntimeError(f"Worker parity failed for {report['parity_failures']}")
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--models", type=Path, required=True)
    parser.add_argument("--device", choices=PROVIDER, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--pairs", type=int, default=5)
    parser.add_argument("--idle-seconds", type=float, default=2.0)
    parser.add_argument(
        "--edit-delay",
        type=float,
        default=0.0,
        help="Idle seconds between warm cache use and edit, outside timed requests",
    )
    args = parser.parse_args()
    if not 0 <= args.edit_delay < args.idle_seconds:
        parser.error("Use a nonnegative edit delay shorter than the idle timeout")
    if args.pairs < 1 or not math.isfinite(args.idle_seconds) or args.idle_seconds <= 0:
        parser.error("Use a positive pair count and idle timeout")
    run(
        args.models.resolve(),
        args.device,
        args.output.resolve(),
        args.pairs,
        args.idle_seconds,
        args.edit_delay,
    )


if __name__ == "__main__":
    main()
