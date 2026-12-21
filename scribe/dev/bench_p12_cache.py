"""From scribe/ run uv run python -m dev.bench_p12_cache --out cache.jsonl."""

import argparse
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
from time import perf_counter_ns

import numpy as np
import soundfile as sf

from audio.assemble import apply_loudness_gain, gains_for_peaks
from audio.speech_check import CLIP_THRESHOLD, inspect_speech
from tts import cache, cache_management, packed_cache
from tts.base import SAMPLE_RATE

BATCH = 8
TEXT = "The lantern glowed beside the door."


def fixtures():
    t = np.arange(2 * SAMPLE_RATE) / SAMPLE_RATE
    tone = np.sin(2 * np.pi * 220 * t).astype(np.float32)
    edge = tone * 0.3
    edge[:48] = CLIP_THRESHOLD + 0.000001
    cases = {
        "normal": tone * 0.3,
        "quiet": tone * 0.008,
        "silence": np.zeros_like(tone),
        "clipped": np.clip(tone * 1.3, -1, 1),
        "clip_boundary": edge,
    }
    rng = np.random.default_rng(78)
    for i in range(64 - len(cases)):
        carrier = np.sin(2 * np.pi * (120 + i) * t)
        envelope = 0.2 + 0.1 * np.cos(2 * np.pi * 3 * t)
        cases[f"modulated_{i}"] = (carrier * envelope + rng.normal(0, 0.003, t.size)).astype("f4")
    return cases


def inspect(source, decoded):
    peak = float(np.abs(decoded).max())
    gained = apply_loudness_gain(decoded)
    error = decoded - source
    gain_error = gained - apply_loudness_gain(source)
    return {
        "source_reasons": inspect_speech(source, TEXT),
        "decoded_reasons": inspect_speech(decoded, TEXT),
        "source_peak": float(np.abs(source).max()),
        "decoded_peak": peak,
        "clip_samples": int(np.count_nonzero(np.abs(decoded) >= CLIP_THRESHOLD)),
        "max_error": float(np.abs(error).max()),
        "rms_error": float(np.sqrt(np.mean(error**2))),
        "gain": gains_for_peaks({"voice": peak})["voice"],
        "gained_peak": float(np.abs(gained).max()),
        "gained_max_error": float(np.abs(gain_error).max()),
    }


if os.name == "nt":
    import ctypes
    import msvcrt

    class FileStandardInfo(ctypes.Structure):
        _fields_ = [
            ("AllocationSize", ctypes.c_int64),
            ("EndOfFile", ctypes.c_int64),
            ("NumberOfLinks", ctypes.c_uint32),
            ("DeletePending", ctypes.c_ubyte),
            ("Directory", ctypes.c_ubyte),
        ]


def allocated_bytes(path: Path, stat: os.stat_result) -> int | None:
    if os.name != "nt":
        return stat.st_blocks * 512 if hasattr(stat, "st_blocks") else None
    info = FileStandardInfo()
    try:
        with path.open("rb") as file:
            handle = ctypes.c_void_p(msvcrt.get_osfhandle(file.fileno()))
            # FILE_INFO_BY_HANDLE_CLASS.FileStandardInfo = 1
            if ctypes.windll.kernel32.GetFileInformationByHandleEx(
                handle, 1, ctypes.byref(info), ctypes.sizeof(info)
            ):
                return info.AllocationSize
    except (OSError, AttributeError):
        return None
    return None


def footprint(directory):
    sizes = {}
    allocated = {}
    for path in directory.iterdir():
        if path.is_file():
            stat = path.stat()
            sizes[path.name] = stat.st_size
            allocated[path.name] = allocated_bytes(path, stat)
    return {
        "bytes": sum(sizes.values()),
        "allocated_bytes": None if None in allocated.values() else sum(allocated.values()),
        "wal_allocated_bytes": allocated.get(packed_cache.DB_NAME + "-wal", 0),
        "shm_allocated_bytes": allocated.get(packed_cache.DB_NAME + "-shm", 0),
        "files": len(sizes),
        "wal_bytes": sizes.get(packed_cache.DB_NAME + "-wal", 0),
        "shm_bytes": sizes.get(packed_cache.DB_NAME + "-shm", 0),
    }


def measure(root, cases, row):
    directory = root / "book" / "cache"
    entries = [
        (cache.cache_path(directory, cache.cache_key(name, "voice", 1, 1, "p12")), pcm)
        for name, pcm in cases.items()
    ]
    row.update(
        batch_size=BATCH,
        sample_rate=SAMPLE_RATE,
        entries=len(entries),
        batch_write_ns=[],
        warm_read_ns=[],
        probes={},
    )
    for i in range(0, len(entries), BATCH):
        batch = entries[i : i + BATCH]
        start = perf_counter_ns()
        cache._store_batch(batch, SAMPLE_RATE)
        row["batch_write_ns"].append(perf_counter_ns() - start)

    stored = cache_management.inventory(root)
    row["packed_entries"] = sum(item.packed for item in stored.entries)
    if (
        stored.errors
        or len(stored.entries) != len(entries)
        or any(item.packed != (row["format"] == "sqlite16") for item in stored.entries)
    ):
        raise RuntimeError("Missing writes or unexpected storage format")

    for name, (path, source) in zip(cases, entries, strict=True):
        start = perf_counter_ns()
        decoded = cache._read_cached(path, SAMPLE_RATE)
        row["warm_read_ns"].append(perf_counter_ns() - start)
        if decoded is None or decoded.shape != source.shape:
            raise RuntimeError(f"Missing or incomplete hit for {name}")
        if not name.startswith("modulated_"):
            row["probes"][name] = inspect(source, decoded)
        bits = 16 if row["format"] == "sqlite16" else 24
        if not np.all(np.abs(decoded - source) <= 2 ** (1 - bits)):
            raise RuntimeError(f"Error exceeds one quantization step for {name}")

    row["before"] = footprint(directory)
    start = perf_counter_ns()
    cache_management.report(root, prune=True, max_gb=0)
    row["prune_ns"] = perf_counter_ns() - start
    row["after"] = footprint(directory)
    row["reclaimed_bytes"] = row["before"]["bytes"] - row["after"]["bytes"]
    before = row["before"]["allocated_bytes"]
    after = row["after"]["allocated_bytes"]
    row["reclaimed_allocated_bytes"] = (
        before - after if before is not None and after is not None else None
    )
    remaining = cache_management.inventory(root)
    if remaining.errors or remaining.entries or row["reclaimed_bytes"] <= 0:
        raise RuntimeError("Pruning failed to empty the cache and reclaim file bytes")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    cases = fixtures()
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with args.out.open("x", encoding="utf-8") as log:
        for cycle in range(1, 6):
            formats = ("loose", "sqlite16")
            for backend in formats if cycle % 2 else reversed(formats):
                os.environ["SCRIBE_CACHE_FORMAT"] = backend
                row = {"cycle": cycle, "format": backend, "libsndfile": sf.__libsndfile_version__}
                try:
                    with TemporaryDirectory() as tmp:
                        measure(Path(tmp), cases, row)
                except Exception as exc:
                    row["error"] = type(exc).__name__
                    raise
                finally:
                    print(json.dumps(row, allow_nan=False), file=log, flush=True)


if __name__ == "__main__":
    main()
