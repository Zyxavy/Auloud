"""Summarize raw am instrument -w output from an isolated Player benchmark."""

import argparse
import json
import math
from pathlib import Path
from statistics import median

MARKER = "INSTRUMENTATION_STATUS: performanceMeasurements="


def distribution(values):
    return {"median": median(values), "min": min(values), "max": max(values)}


def summarize(output, trials, count):
    if trials < 1 or count < 1:
        raise ValueError("Expected positive trial and fixture counts")
    lines = output.splitlines()
    if "OK (2 tests)" not in [line.strip() for line in lines]:
        raise ValueError("Both import and speech instrumentation must pass")
    groups = {"epub": {}, "pdf": {}, "speech": {}}
    for line in lines:
        _, marker, payload = line.partition(MARKER)
        if not marker:
            continue
        row = json.loads(payload)
        group = groups[row["format"]]
        trial = row["trial"]
        if trial in group:
            raise ValueError("Duplicate measurement")
        group[trial] = row
    result = {}
    for name, group in groups.items():
        if set(group) != set(range(1, trials + 1)):
            raise ValueError(f"Incomplete {name} trials")
        rows = list(group.values())
        if name == "speech":
            voices = {r["voice"] for r in rows}
            if len(voices) != 1 or not all(voices):
                raise ValueError("Expected one offline voice")
            gaps = []
            for row in rows:
                starts, ends = row["starts_ms"], row["ends_ms"]
                if len(starts) != 8 or len(ends) != 8:
                    raise ValueError("Expected eight speech callbacks per trial")
                times = [t for pair in zip(starts, ends) for t in pair]
                if times != sorted(times) or times[0] < 0:
                    raise ValueError("Out-of-order callbacks")
                gaps.extend(a - b for a, b in zip(starts[1:], ends))
            result[name] = {
                "voice": voices.pop(),
                "first_callback_ms": distribution([r["starts_ms"][0] for r in rows]),
                "callback_gaps": len(gaps),
                "gap_p95_ms": sorted(gaps)[math.ceil(0.95 * len(gaps)) - 1],
            }
            continue
        for r in rows:
            if (
                r["count"] != count
                or r["chapters"] != (count if name == "epub" else math.ceil(count / 20))
                or not 0 <= r["first_ms"] <= r["complete_ms"]
                or r["reopen_ms"] < 0
                or not 0 < r["pss_start_kb"] <= r["pss_peak_kb"]
                or r["samples"] < 2
            ):
                raise ValueError(f"Invalid {name} measurement")
        result[name] = {
            key: distribution([r[key] for r in rows])
            for key in (
                "first_ms",
                "complete_ms",
                "reopen_ms",
                "pss_start_kb",
                "pss_peak_kb",
            )
        }
    return {"trials": trials, "units": count, **result}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture", type=Path)
    parser.add_argument("--trials", type=int, default=5)
    parser.add_argument("--count", type=int, default=20)
    args = parser.parse_args()
    raw = args.capture.read_text(encoding="utf-8-sig")
    print(json.dumps(summarize(raw, args.trials, args.count), indent=2))
