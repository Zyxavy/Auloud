"""Validate screen-off playback traces and summarize callback timing and power."""

import argparse
import itertools
import json
import math
from pathlib import Path
from statistics import median


def summarize(text: str, seconds: int) -> dict:
    rows = [json.loads(line) for line in text.splitlines() if line.strip()]
    samples = [r for r in rows if "voice" in r]
    if seconds < 15 or len(samples) < 2:
        raise ValueError("Missing samples")
    first, last = samples[0], samples[-1]
    if first["time_ms"] > 1000 or not seconds * 1000 <= last["time_ms"] <= seconds * 1000 + 5000:
        raise ValueError("Incomplete session")
    previous = -1
    for row in samples:
        if not 0 < row["time_ms"] - previous < 35_000:
            raise ValueError("Invalid sample cadence")
        previous = row["time_ms"]
        if (
            row["interactive"]
            or not row["held"]
            or row["arm64"]
            or row["pss_kb"] <= 0
            or row["plugged"] < 0
            or row["plugged"] != first["plugged"]
            or row["voice"] != first["voice"]
        ):
            raise ValueError("Changed test conditions")
    starts, ends, focus = [], [], []
    for row in rows:
        if "voice" in row:
            if row["completed"] != len(ends):
                raise ValueError("Inconsistent completion count")
            continue
        if row["event"] == "focus":
            focus.append(row)
            continue
        starting = len(starts) == len(ends)
        if row["event"] != ("start" if starting else "done") or row["id"] != f"s1:{len(ends) + 1}":
            raise ValueError("Interrupted or reordered speech")
        (starts if starting else ends).append(row["time_ms"])
    times = [row["time_ms"] for row in rows if row.get("event") in ("start", "done")]
    if len(ends) < 2 or any(
        b - a < 0 or b - a >= 30_000 for a, b in zip([0, *times], [*times, last["time_ms"]])
    ):
        raise ValueError("Stalled or insufficient speech")
    gaps = [start - end for start, end in zip(starts[1:], ends)]
    window = max(1, len(samples) // 6)
    pss = [r["pss_kb"] for r in samples]
    delta = [b - a for a, b in itertools.pairwise(starts)]
    half = len(delta) // 2
    return {
        "voice": first["voice"],
        "plugged": first["plugged"],
        "elapsed_ms": last["time_ms"],
        "samples": len(samples),
        "completed": len(ends),
        "focus": focus,
        "first_ms": starts[0],
        "gap_p95_ms": sorted(gaps)[math.ceil(0.95 * len(gaps)) - 1],
        "gap_max_ms": max(gaps),
        "gaps_over_1s": sum(gap > 1000 for gap in gaps),
        "first_half_interval_ms": median(delta[:half]) if half else None,
        "last_half_interval_ms": median(delta[-half:]) if half else None,
        "underruns": last["underruns"],
        "pss_first_kb": median(pss[:window]),
        "pss_last_kb": median(pss[-window:]),
        "pss_peak_kb": max(pss),
        "charge_uah": [first["charge_uah"], last["charge_uah"]],
        "level": [first["level"], last["level"]],
        "peak_temp_deci_c": max(r["temp_deci_c"] for r in samples),
        "peak_thermal": max(r["thermal"] for r in samples),
    }


def assembly(text: str) -> dict:
    rows = [json.loads(line) for line in text.splitlines() if line.strip()]
    if len(rows) != 10:
        raise ValueError("Expected five pairs")
    source, loops = rows[0]["before"]["plugged"], rows[0]["loops"]
    if source < 0 or not 1 <= loops <= 500:
        raise ValueError("Invalid workload or power source")
    for index, row in enumerate(rows):
        if (
            row["pair"] != index // 2 + 1
            or row["native"] is not (index % 4 in (1, 2))
            or row["loops"] != loops
            or row["samples"] != loops * 3_600_000
            or row["duration_ms"] != loops * 150_000
            or min(row["elapsed_ms"], row["cpu_ms"], row["thread_ns"]) <= 0
        ):
            raise ValueError("Invalid pair order or work")
        for sample in (row["before"], row["after"]):
            if sample["arm64"] or sample["interactive"] or sample["plugged"] != source:
                raise ValueError("Changed assembly conditions")

    def distribution(values):
        return {"median": median(values), "min": min(values), "max": max(values)}

    results = {"plugged": source, "loops": loops}
    for name in ("kotlin", "native"):
        group = [r for r in rows if r["native"] == (name == "native")]
        charges = [(r["before"]["charge_uah"], r["after"]["charge_uah"]) for r in group]
        results[name] = {
            "elapsed_ms": distribution([r["elapsed_ms"] for r in group]),
            "cpu_ms": distribution([r["cpu_ms"] for r in group]),
            "thread_ms": distribution([r["thread_ns"] / 1e6 for r in group]),
            "drain_uah": distribution([a - b for a, b in charges])
            if source == 0 and all(a >= b > 0 for a, b in charges)
            else None,
        }
    return results


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("trace", type=Path)
    parser.add_argument("--seconds", type=int, default=3600)
    parser.add_argument("--assembly", action="store_true")
    args = parser.parse_args()
    text = args.trace.read_text(encoding="utf-8")
    print(json.dumps(assembly(text) if args.assembly else summarize(text, args.seconds), indent=2))
