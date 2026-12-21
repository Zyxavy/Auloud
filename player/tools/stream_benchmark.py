"""Collect or summarize paired, muted neural playback trials on an isolated Player."""

import argparse
import json
import math
import statistics
import subprocess
from pathlib import Path

PACKAGE = "app.auloud.player.streambench"
PACKS = ("system", "piper", "nano-fp32")


def schedule():
    for trial in range(1, 6):
        for pack in PACKS if trial % 2 else reversed(PACKS):
            yield pack, trial


def collect(serial, directory):
    directory.mkdir(parents=True, exist_ok=False)
    adb = ["adb", "-s", serial]
    with (directory / "trials.jsonl").open("x", encoding="utf-8") as out:
        for pack, trial in schedule():
            name = f"{pack}-{trial}"
            print(name, flush=True)
            result = subprocess.check_output(
                adb
                + [
                    "shell",
                    "am",
                    "instrument",
                    "-w",
                    "-e",
                    "class",
                    "app.auloud.player.tts.NeuralPlaybackTest",
                    "-e",
                    "pack",
                    pack,
                    "-e",
                    "trial",
                    str(trial),
                    f"{PACKAGE}.test/androidx.test.runner.AndroidJUnitRunner",
                ],
                timeout=160,
            )
            (directory / f"{name}.txt").write_bytes(result)
            if b"OK (1 test)" not in result:
                raise RuntimeError(f"Instrumentation failed for {name}")
            row = json.loads(
                subprocess.check_output(
                    adb + ["exec-out", "run-as", PACKAGE, "cat", "files/trial.json"],
                    timeout=15,
                )
            )
            if (row["pack"], row["trial"]) != (pack, trial):
                raise ValueError(f"Unexpected result for {name}")
            print(json.dumps(row), file=out, flush=True)
    return directory / "trials.jsonl"


def summarize(rows):
    if [(r["pack"], r["trial"]) for r in rows] != list(schedule()):
        raise ValueError("Expected five alternating rounds")
    passages = {}
    for r in rows:
        starts, ends = r["starts_ms"], r["ends_ms"]
        if (
            len(starts) != 8
            or len(ends) != 8
            or len(r["lines"]) != 8
            or r["lines"] != passages.setdefault(r["trial"], r["lines"])
            or r["first_ms"] != starts[0]
            or not all(math.isfinite(x) and x > 0 for x in starts + ends)
            or any(a >= b for a, b in zip(starts, ends))
            or r["pss_peak_kb"] < r["pss_start_kb"]
            or r["pss_start_kb"] <= 0
            or (r["pack"] != "system" and r["underruns"] < 0)
            or r["peak_buffer_bytes"] < 0
            or r["gaps_ms"] != [a - b for a, b in zip(starts[1:], ends)]
            or any(g < 0 for g in r["gaps_ms"])
        ):
            raise ValueError("Invalid playback timeline or counters")

    report = {}
    for pack in PACKS:
        trials = [r for r in rows if r["pack"] == pack]
        gaps = sorted(gap for r in trials for gap in r["gaps_ms"])
        metrics = {}
        for key in (
            "first_ms",
            "pss_peak_kb",
            "peak_buffer_bytes",
            "stop_ms",
            "restart_ms",
        ):
            if pack == "system" and key not in ("first_ms", "pss_peak_kb"):
                continue
            values = [r[key] for r in trials]
            metrics[key] = [statistics.median(values), min(values), max(values)]
        report[pack] = {
            **metrics,
            "p95_gap_ms": gaps[math.ceil(0.95 * len(gaps)) - 1],
            "max_gap_ms": gaps[-1],
            "underruns": None
            if pack == "system"
            else sum(r["underruns"] for r in trials),
            "screen_off_at_both_ends": sum(
                not r["interactive_start"] and not r["interactive_end"] for r in trials
            ),
        }
    return report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial")
    parser.add_argument(
        "path",
        type=Path,
        help="New output directory with --serial, otherwise existing JSONL",
    )
    args = parser.parse_args()
    source = collect(args.serial, args.path) if args.serial else args.path
    print(
        json.dumps(
            summarize(
                [json.loads(s) for s in source.read_text(encoding="utf-8").splitlines()]
            ),
            indent=2,
        )
    )
