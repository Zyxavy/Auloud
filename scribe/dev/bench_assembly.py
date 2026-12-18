"""Phase 2 warm-cache assembly benchmark. Run from scribe/ with
uv run --locked --extra ui python dev/bench_assembly.py > assembly.json

The baseline uses the retained acbe1df Python implementation. Elapsed time
includes FLAC decoding through PCM16 hashing, excluding imports and setup.
Peak RSS covers the whole worker process, including native allocations.
"""

import argparse
import ctypes
import hashlib
import json
import statistics
import subprocess
import sys
import tempfile
import time
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from audio import assemble, encode  # noqa: E402
from bundle.models import Block, ChapterFile, Sentence  # noqa: E402
from tts.base import SAMPLE_RATE  # noqa: E402
from tts.cache import _read_flac, _write_flac_atomic  # noqa: E402

VOICES = {"narrator": 0.85, "dialogue": 1.1}


def peak_rss_bytes():
    if sys.platform != "win32":
        import resource

        return resource.getrusage(resource.RUSAGE_SELF).ru_maxrss * (
            1 if sys.platform == "darwin" else 1024
        )

    class ProcessMemoryCounters(ctypes.Structure):
        _fields_ = [
            ("cb", ctypes.c_uint32),
            ("PageFaultCount", ctypes.c_uint32),
            ("PeakWorkingSetSize", ctypes.c_size_t),
            ("remaining", ctypes.c_size_t * 7),
        ]

    counters = ProcessMemoryCounters()
    counters.cb = ctypes.sizeof(counters)
    kernel = ctypes.windll.kernel32
    if not kernel.K32GetProcessMemoryInfo(ctypes.c_void_p(-1), ctypes.byref(counters), counters.cb):
        raise ctypes.WinError()
    return counters.PeakWorkingSetSize


def prepare(cache):
    # Each pair lasts eight seconds including the two paragraph pauses.
    for voice, seconds, hz, amplitude in (
        ("narrator", 4, 220, 0.25),
        ("dialogue", 3, 330, 0.55),
    ):
        t = np.arange(seconds * SAMPLE_RATE) / SAMPLE_RATE
        tone = amplitude * np.sin(2 * np.pi * hz * t)
        _write_flac_atomic(cache / f"{voice}.flac", tone.astype(np.float32), SAMPLE_RATE)


def baseline_chunks(result):
    pcm = assemble.apply_loudness_gain(result.pcm)
    for start in range(0, len(pcm), encode.CHUNK_SAMPLES):
        yield encode._float_to_int16_bytes(pcm[start : start + encode.CHUNK_SAMPLES])


def measure(mode, cache, minutes):
    implementation = assemble
    if mode == "stream":
        from audio import native, stream

        if not native.available():
            raise RuntimeError("Native assembly unavailable")
        implementation = stream

    blocks = [
        Block(i, "para", sentences=[Sentence(i, voice, f"{voice} tone.")])
        for i, voice in enumerate(list(VOICES) * (minutes * 15 // 2), 1)
    ]
    chapter = ChapterFile("2.0", 1, "Tones", blocks=blocks)

    def synth(sentence):
        return _read_flac(cache / f"{sentence.speaker}.flac", SAMPLE_RATE)

    digest = hashlib.sha256()
    size = 0
    start = time.perf_counter()
    result = implementation.assemble_chapter(
        chapter, synth, voice_of=lambda s: s.speaker, gain_of=lambda s: VOICES[s.speaker]
    )
    try:
        chunks = result.pcm16_chunks() if mode == "stream" else baseline_chunks(result)
        for chunk in chunks:
            digest.update(chunk)
            size += len(chunk)
    finally:
        if mode == "stream":
            result.close()
    elapsed = time.perf_counter() - start
    if size != 2 * result.sample_count or result.sample_count != minutes * 60 * SAMPLE_RATE:
        raise ValueError(f"Unexpected PCM length: {size} bytes")
    if len(result.timings) != len(blocks) or set(result.voice_gains) != set(VOICES):
        raise ValueError("Missing timings or voice gains")
    timings = [(t.sid, t.start_ms, t.end_ms) for t in result.timings]
    return {
        "mode": mode,
        "elapsed_s": elapsed,
        "peak_rss_bytes": peak_rss_bytes(),
        "pcm16_sha256": digest.hexdigest(),
        "timings_sha256": hashlib.sha256(json.dumps(timings).encode()).hexdigest(),
        "voice_gains": result.voice_gains,
        "sample_count": result.sample_count,
        "duration_ms": result.duration_ms,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--minutes", type=int, default=20, help="positive even number")
    parser.add_argument("--baseline-only", action="store_true", help="one smoke run")
    parser.add_argument("--worker", choices=["baseline", "stream"], help=argparse.SUPPRESS)
    parser.add_argument("--cache", type=Path, help=argparse.SUPPRESS)
    args = parser.parse_args()
    if args.minutes <= 0 or args.minutes % 2:
        parser.error("--minutes must be positive and even")
    if args.worker:
        print(json.dumps(measure(args.worker, args.cache, args.minutes)))
        return

    modes = ["baseline"] if args.baseline_only else ["baseline", "stream"]
    runs = []
    with tempfile.TemporaryDirectory() as directory:
        prepare(Path(directory))
        for pair in range(1 if args.baseline_only else 5):
            for mode in reversed(modes) if pair % 2 else modes:
                command = [
                    sys.executable,
                    __file__,
                    "--worker",
                    mode,
                    "--cache",
                    directory,
                    "--minutes",
                    str(args.minutes),
                ]
                runs.append(json.loads(subprocess.check_output(command)))

    summary = {}
    for mode in modes:
        summary[mode] = {}
        for metric in ("elapsed_s", "peak_rss_bytes"):
            values = [r[metric] for r in runs if r["mode"] == mode]
            summary[mode][metric] = {
                "median": statistics.median(values),
                "min": min(values),
                "max": max(values),
            }
    mismatches = [
        key
        for key in runs[0]
        if key not in ("mode", "elapsed_s", "peak_rss_bytes")
        and any(run[key] != runs[0][key] for run in runs)
    ]
    print(json.dumps({"runs": runs, "summary": summary, "mismatches": mismatches}, indent=2))
    if mismatches:
        raise SystemExit("Assembly mismatch: " + ", ".join(mismatches))


if __name__ == "__main__":
    main()
