"""Summarize local PDF1 and unlocked PDF9 logs without exporting device identifiers."""
import argparse
from collections import defaultdict
import json
from math import ceil
from pathlib import Path
from statistics import median


def distribution(samples):
    ordered = sorted(samples)
    if not ordered or ordered[0] < 0:
        raise ValueError("Expected nonnegative timing samples")
    return dict(n=len(ordered), median=median(ordered),
                p95=ordered[ceil(.95 * len(ordered)) - 1], worst=ordered[-1])


def summarize_trials(rows):
    groups = defaultdict(list)
    for row in rows:
        if row["run"].startswith("import-"):
            for field in ("first_ms", "complete_ms", "import_bitmap_ms", "reopen_bitmap_ms"):
                groups[f"{row['count']}/{field}"].append(row[field])
        elif row["run"].startswith("speech-"):
            prefix = f"{row['count']}/{row['target']}/{row['voice_state']}"
            groups[prefix + "/request_to_onStart_ms"].append(row["request_to_onStart_ms"])
            if "init_to_onStart_ms" in row:
                groups[prefix + "/init_to_onStart_ms"].append(row["init_to_onStart_ms"])
    if not groups:
        raise ValueError("No PDF1 timing rows")
    return {name: distribution(values) for name, values in groups.items()}


def summarize_jumps(log):
    passes = []
    for line in log.splitlines():
        if not line.startswith("PDF9 pass="):
            continue
        fields = dict(pair.split("=", 1) for pair in line.split()[1:])
        times = [int(value) for value in fields.pop("draw_ms").split(",")]
        metrics = {key: int(value) for key, value in fields.items()}
        if len(times) != 200 or metrics["pass"] != len(passes) + 1:
            raise ValueError("Expected 200 samples per ordered pass")
        if not 0 < metrics["peak_cache_bytes"] <= metrics["budget"]:
            raise ValueError("Invalid cache measurement")
        passes.append(dict(metrics, forward_ms=distribution(times[:100]), reverse_ms=distribution(times[100:])))
    if len(passes) != 3 or "OK (1 test)" not in log:
        raise ValueError("Missing passes or failed instrumentation")
    return passes


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("measurements", type=Path)
    parser.add_argument("jumps", type=Path)
    args = parser.parse_args()
    with args.measurements.open(encoding="utf-8") as source:
        trials = summarize_trials(json.loads(line) for line in source)
    jumps = summarize_jumps(args.jumps.read_text(encoding="utf-8-sig"))
    print(json.dumps(dict(trials=trials, jumps=jumps), indent=2))
