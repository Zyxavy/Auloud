"""From scribe/ run uv run python -m dev.bench_p13_speech after a release build."""

import json
from collections import Counter
from statistics import median
from time import perf_counter_ns
from unittest.mock import patch

import numpy as np

from audio import native
from audio.speech_check import REASON_CODES, inspect_speech
from dev.bench_p12_cache import TEXT, fixtures
from tts.base import SAMPLE_RATE


def main():
    lib = native._library()
    if not hasattr(lib, "scribe_inspect_speech"):
        raise SystemExit("Build scribe-core with cargo build --release -p scribe-core")
    cases = list(fixtures().values())
    tone = cases[0]
    cases.extend(
        [
            tone[:6000],
            np.tile(tone, 5),
            np.concatenate((tone, np.zeros(2 * SAMPLE_RATE, "f4"), tone)),
            np.concatenate((tone, tone * 0.08)),
        ]
    )
    batch = cases * 8

    def run(library):
        with patch.object(native, "_library", lambda: library):
            start = perf_counter_ns()
            results = [inspect_speech(pcm, TEXT) for pcm in batch]
            return results, (perf_counter_ns() - start) / 1e6

    expected, _ = run(None)
    counts = Counter(reason for reasons in expected for reason in reasons)
    if set(counts) != set(REASON_CODES):
        raise RuntimeError(f"Incomplete corpus {counts}")
    with patch("audio.speech_check._frame_rms", side_effect=RuntimeError("Unexpected fallback")):
        if run(lib)[0] != expected:
            raise RuntimeError("Native warmup disagrees with NumPy")
    timings = {"numpy": [], "rust": []}
    for i in range(5):
        for name in ("rust", "numpy") if i % 2 else ("numpy", "rust"):
            results, ms = run(lib if name == "rust" else None)
            if results != expected:
                raise RuntimeError(f"{name} disagrees with reference at round {i + 1}")
            timings[name].append(ms)
    print(
        json.dumps(
            {
                "library": str(native._library_path()),
                "sentences_per_run": len(batch),
                "samples_per_run": sum(pcm.size for pcm in batch),
                "reasons_per_run": counts,
                "ms": timings,
                "median_ms": {name: median(times) for name, times in timings.items()},
            },
            indent=2,
        )
    )


if __name__ == "__main__":
    main()
