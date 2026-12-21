# Auloud Scribe turns ebooks into multi-voice audiobooks (PC tool).
# Copyright (C) 2026 Zyxavy
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU Affero General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
# GNU Affero General Public License for more details.
#
# You should have received a copy of the GNU Affero General Public License
# along with this program.  If not, see <https://www.gnu.org/licenses/>.

"""Compare Rust worker frame sizes on a fixed, self-written Kokoro workload.

Run from scribe/ with a release SCRIBE_ORCHESTRATOR and local Kokoro weights.
Use a fresh --output directory for each run. Logs and audio caches stay there.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import random
import shutil
import subprocess
import sys
import threading
import time
from itertools import product
from pathlib import Path
from statistics import median

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from build import BuildStoppedError  # noqa: E402
from rust_engine import find_orchestrator_binary, run_rust_build  # noqa: E402
from tts.cache import _read_cached  # noqa: E402

SIZES = (8, 16, 32, 64)
NAMES = ("Ada", "Ben", "Clara", "David", "Ella", "Felix", "Grace", "Hugo")
PLACES = ("the station", "the workshop", "the bridge", "the library", "the river", "the gate")
LINES = (
    "{name} waited by {place}.",
    "Did {name} leave a package near {place}?",
    "{name} left a note beside {place}, where a lantern shone through the fog.",
    "When the rain stopped, {name} walked back to {place} "
    "and asked whether the evening train had already left.",
)


def workload() -> list[dict]:
    sentences = [
        {
            "sid": index + 1,
            "text": LINES[(index + index // 7) % len(LINES)].format(name=name, place=place),
            "voice": ("af_bella", "am_adam")[index % 2],
            "speed": (0.95, 1.0, 1.05)[index % 3],
        }
        for index, (name, place) in enumerate(product(NAMES, PLACES))
    ]
    # A long chapter fills multiple frames. The second chapter exercises the tail.
    second = [
        {**line, "text": line["text"].replace(" waited", " quietly waited"), "voice": "af_heart"}
        for line in reversed(sentences)
    ]
    for sid, item in enumerate(second, 1):
        item["sid"] = sid
    return [
        {
            "index": 1,
            "title": "Morning",
            "sentences": sentences
            + [{**line, "sid": sid, "voice": "am_michael"} for sid, line in enumerate(second, 49)],
        },
        {"index": 2, "title": "Evening", "sentences": second[:11]},
    ]


def sample_gpu(stop: threading.Event, samples: list[int]) -> None:
    command = [
        "nvidia-smi",
        "--query-gpu=memory.used",
        "--format=csv,noheader,nounits",
    ]
    while not stop.is_set():
        try:
            reading = subprocess.check_output(command, text=True, timeout=3)
            samples.append(int(reading.splitlines()[0]))
        except (OSError, ValueError, IndexError, subprocess.SubprocessError):
            return
        stop.wait(0.75)


def inspect_results(path: Path, chapters: list[dict]) -> tuple[list[dict], int]:
    stored = json.loads(path.read_text(encoding="utf-8"))["chapters"]
    if [chapter["index"] for chapter in stored] != [chapter["index"] for chapter in chapters]:
        raise RuntimeError("Chapter order changed.")
    signatures = []
    hits = 0
    for want, actual in zip(chapters, stored):
        results = actual["results"]
        if [result["index"] for result in results] != [item["sid"] for item in want["sentences"]]:
            raise RuntimeError("Sentence order or count changed.")
        for result in results:
            sample_rate = result["sample_rate"]
            audio = _read_cached(Path(result["audio_path"]), sample_rate)
            if audio is None or not audio.any():
                raise RuntimeError("Missing, undecodable or silent sentence audio.")
            if len(audio) * 1000 // sample_rate != result["duration_ms"]:
                raise RuntimeError("Reported timing differs from the cached sentence length.")
            signatures.append(
                {
                    "cache_key": result["cache_key"],
                    "duration_ms": result["duration_ms"],
                    "pcm_sha256": hashlib.sha256(audio.tobytes()).hexdigest(),
                }
            )
            hits += int(result["cache_hit"])
    if len({row["cache_key"] for row in signatures}) != len(signatures):
        raise RuntimeError("The fixture has duplicate cache keys.")
    return signatures, hits


def run_case(
    args: argparse.Namespace,
    chapters: list[dict],
    folder: Path,
    size: int,
    phase: str,
) -> dict:
    samples: list[int] = []
    stop_gpu = threading.Event()
    sampler = threading.Thread(target=sample_gpu, args=(stop_gpu, samples), daemon=True)
    if shutil.which("nvidia-smi"):
        sampler.start()
    requested_stop = None

    def on_progress(event):
        nonlocal requested_stop
        if phase == "pause" and event["done"] < event["total"] and requested_stop is None:
            requested_stop = time.perf_counter()

    start = time.perf_counter()
    try:
        run_rust_build(
            book_id="worker-frame-benchmark",
            chapters=chapters,
            models_dir=str(args.models),
            device=args.device,
            work_dir=folder,
            cache_dir=str(folder / "cache"),
            workers=args.workers,
            batch_size=size,
            worker_threads=args.threads,
            progress_listener=on_progress,
            stopped_fn=lambda: requested_stop is not None,
        )
    except BuildStoppedError:
        if requested_stop is None:
            raise
    finally:
        wall = time.perf_counter() - start
        stop_gpu.set()
        if sampler.ident is not None:
            sampler.join()
    row = {
        "size": size,
        "phase": phase,
        "seconds": round(wall, 3),
        "peak_vram_mib": max(samples, default=None),
    }
    if phase == "pause":
        if requested_stop is None:
            raise RuntimeError("No progress event arrived before the render finished.")
        row["stop_seconds"] = round(start + wall - requested_stop, 3)
        row["cached_before_resume"] = len(list((folder / "cache").glob("*.flac")))
    else:
        signatures, hits = inspect_results(folder / "build_results.json", chapters)
        row["hits"] = hits
        row["rtf"] = round(sum(item["duration_ms"] for item in signatures) / (1000 * wall), 3)
        row["sentences"] = signatures
        if phase == "warm" and hits != len(signatures):
            raise RuntimeError("The warm render missed the cache.")
        if phase == "cold" and hits:
            raise RuntimeError("The cold render already had cache hits.")
        if phase == "resume" and not 0 < hits < len(signatures):
            raise RuntimeError("The resumed render did not reuse a partial cache.")
    print(json.dumps({key: value for key, value in row.items() if key != "sentences"}), flush=True)
    return row


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--models", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--device", choices=("cpu", "cuda"), required=True)
    parser.add_argument("--workers", type=int, default=2)
    parser.add_argument("--threads", type=int, default=4)
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--pause-resume", action="store_true")
    args = parser.parse_args()
    if args.repeats < 1:
        parser.error("--repeats must be positive")
    args.models = args.models.resolve()
    args.output = args.output.resolve()
    binary = find_orchestrator_binary()
    if not binary:
        parser.error("Set SCRIBE_ORCHESTRATOR to the release binary.")
    args.output.mkdir(parents=True, exist_ok=False)
    chapters = workload()
    rows = []
    report = {
        "orchestrator": binary,
        "orchestrator_sha256": hashlib.sha256(Path(binary).read_bytes()).hexdigest(),
        "device": args.device,
        "workers": args.workers,
        "threads": args.threads,
        "rows": rows,
    }

    def measure(size, phase, folder):
        rows.append(run_case(args, chapters, folder, size, phase))
        (args.output / "measurements.json").write_text(
            json.dumps(report, indent=2), encoding="utf-8"
        )

    order = random.Random(216)
    for repeat in range(args.repeats):
        sizes = list(SIZES)
        order.shuffle(sizes)
        for size in sizes:
            folder = args.output / f"repeat-{repeat + 1}-frame-{size}"
            measure(size, "cold", folder)
            measure(size, "warm", folder)
    if args.pause_resume:
        for size in SIZES:
            folder = args.output / f"pause-frame-{size}"
            measure(size, "pause", folder)
            measure(size, "resume", folder)
    print(
        "Median wall seconds",
        {
            size: {
                phase: median(
                    row["seconds"] for row in rows if row["size"] == size and row["phase"] == phase
                )
                for phase in ("cold", "warm")
            }
            for size in SIZES
        },
    )


if __name__ == "__main__":
    main()
