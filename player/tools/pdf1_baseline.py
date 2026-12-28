"""Capture PDF1 from an installed performance APK pair on one approved device."""
import argparse
import json
from pathlib import Path
import subprocess

PACKAGE = "app.auloud.player.performance"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial")
    parser.add_argument("output", type=Path)
    parser.add_argument("--trials", type=int, default=10)
    parser.add_argument("--counts", nargs="+", type=int, choices=(20, 100, 1000), default=[20, 100, 1000])
    parser.add_argument("--voice")
    parser.add_argument("--skip-speech", action="store_true")
    args = parser.parse_args()
    if args.trials < 1:
        parser.error("trials must be positive")
    if len(set(args.counts)) != len(args.counts):
        parser.error("counts must be unique")
    args.output.mkdir(parents=True, exist_ok=True)
    if any(args.output.iterdir()):
        parser.error("output directory must be empty")
    adb = ["adb", "-s", args.serial]
    failures = []
    splits = []

    def capture(name, test, count, trial, expected, target=None):
        command = adb + [
            "shell", "am", "instrument", "-w", "-r",
            "-e", "class", "app.auloud.player." + test,
            "-e", "pdf1", "true", "-e", "trials", "1", "-e", "count", str(count),
        ]
        if target:
            command.extend(["-e", "target", target])
            if args.voice:
                command.extend(["-e", "voice", args.voice])
        command.append(PACKAGE + ".test/androidx.test.runner.AndroidJUnitRunner")
        print(name, flush=True)
        result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        with (args.output / (name + ".log")).open("xb") as raw:
            raw.write(result.stdout)
        log = result.stdout.decode("utf-8", errors="replace")
        prefix = "INSTRUMENTATION_STATUS: performanceMeasurements="
        rows = []
        for line in log.splitlines():
            if line.startswith(prefix):
                try:
                    rows.append(json.loads(line[len(prefix):]))
                except json.JSONDecodeError:
                    failures.append(f"Malformed measurement in {name}.log")
        with (args.output / "measurements.jsonl").open("a", encoding="utf-8") as out:
            for row in rows:
                row.update(run=name, process_trial=trial, serial=args.serial)
                print(json.dumps(row), file=out)
                if row.get("split_text"):
                    splits.append(f"{name} {row['file']} page {row['page']}")
        if result.returncode or "OK (1 test)" not in log or len(rows) != expected:
            message = f"See {name}.log, received {len(rows)} of {expected} rows"
            if test == "ingest.ImportBaselineTest":
                raise RuntimeError(message)
            failures.append(message)
        if target:
            page = 1 if target == "early" else count * 9 // 10
            labels = [(r.get("count"), r.get("target"), r.get("page"), r.get("voice_state"))
                      for r in rows]
            if labels != [(count, target, page, state) for state in ("new_driver", "warm")]:
                failures.append(f"See {name}.log, unexpected speech labels {labels}")

    for count in args.counts:
        for trial in range(1, args.trials + 1):
            capture(f"import-{count}-{trial}", "ingest.ImportBaselineTest", count, trial, 1)
        capture(f"placement-{count}", "ingest.PdfPlacementTest", count, 1, 11)
        pull = subprocess.run(adb + ["pull", f"/sdcard/Android/data/{PACKAGE}/files/pdf1-{count}",
                                     str(args.output / f"pdf1-{count}")])
        if pull.returncode:
            failures.append(f"Failed to pull pdf1-{count}")
        if not args.skip_speech:
            for trial in range(1, args.trials + 1):
                for target in ("early", "late"):
                    capture(f"speech-{count}-{target}-{trial}", "tts.SpeechBaselineTest",
                            count, trial, 2, target)
    if splits:
        print("PDFBox split text in " + ", ".join(splits), flush=True)
    if failures:
        raise RuntimeError("\n".join(failures))


if __name__ == "__main__":
    main()
