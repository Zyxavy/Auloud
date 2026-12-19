"""Run the installed, isolated full Player benchmark on one explicitly selected device."""

import argparse
import json
import subprocess
import wave
from pathlib import Path

PACKAGE = "app.auloud.player.voicesbench"
CONFIGS = [("system", 0), ("piper", 2)] + [
    (pack, threads)
    for threads in range(1, 5)
    for pack in ("nano-int8", "micro", "nano-fp32")
]


def run(serial, out, configs, trials, repeats, varied=False):
    def adb(*args):
        return subprocess.check_output(["adb", "-s", serial, *args], timeout=900)

    def read(name):
        return adb("exec-out", "run-as", PACKAGE, "cat", f"files/{name}")

    out.mkdir(parents=True, exist_ok=False)
    with (out / "trials.jsonl").open("x", encoding="utf-8") as records:
        for trial in range(1, trials + 1):
            for pack, threads in configs if trial % 2 else reversed(configs):
                name = f"{pack}-{threads}-{trial}"
                print(name, flush=True)
                log = adb(
                    "shell",
                    "am",
                    "instrument",
                    "-w",
                    "-e",
                    "class",
                    "app.auloud.player.tts.VoiceBenchmarkTest",
                    "-e",
                    "pack",
                    pack,
                    "-e",
                    "threads",
                    str(threads),
                    "-e",
                    "trial",
                    str(trial),
                    "-e",
                    "repeats",
                    str(repeats),
                    "-e",
                    "passage",
                    "varied" if varied else "repeated",
                    f"{PACKAGE}.test/androidx.test.runner.AndroidJUnitRunner",
                )
                (out / f"{name}.txt").write_bytes(log)
                if b"OK (1 test)" not in log:
                    raise RuntimeError(f"Instrumentation failed for {name}")
                row = json.loads(read("trial.json"))
                if (row["pack"], row["threads"], row["trial"]) != (
                    pack,
                    threads,
                    trial,
                ) or len(row["calls"]) != 1 + 4 * repeats:
                    raise ValueError(f"Unexpected measurement for {name}")
                if varied and len(row.get("lines", [])) != 48:
                    raise ValueError(f"Missing varied passage for {name}")
                print(json.dumps(row), file=records, flush=True)
                if trial == 1:
                    cold = row["calls"][0]
                    pcm = read("sample.pcm")
                    if len(pcm) != cold["samples"] * 2:
                        raise ValueError(f"Incomplete audio for {name}")
                    with wave.open(str(out / f"{name}.wav"), "wb") as audio:
                        audio.setparams((1, 2, cold["hz"], 0, "NONE", "NONE"))
                        audio.writeframes(pcm)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--trials", type=int, default=5)
    workload = parser.add_mutually_exclusive_group()
    workload.add_argument("--repeats", type=int, default=1)
    workload.add_argument(
        "--varied", action="store_true", help="48 fresh sentences per round"
    )
    parser.add_argument(
        "--config", action="append", choices=[f"{p}-{t}" for p, t in CONFIGS]
    )
    args = parser.parse_args()
    if min(args.trials, args.repeats) < 1:
        parser.error("trials and repeats must be positive")
    if args.varied and args.trials > 5:
        parser.error("the varied passage supports up to five rounds")
    selected = [
        (p, t) for p, t in CONFIGS if not args.config or f"{p}-{t}" in args.config
    ]
    run(
        args.serial,
        args.out,
        selected,
        args.trials,
        12 if args.varied else args.repeats,
        args.varied,
    )
