"""Read Player debug callbacks and process memory during one live reading."""

import argparse
import json
import re
import subprocess
import tempfile
import time


def summarize(lines):
    queued = {}
    starts = []
    errors = []
    gaps = {"changed": [], "same": []}
    previous = tap = startup = None
    for line in lines:
        if "listen tap " in line or "listen autoplay " in line:
            tap = int(line.split(" t=")[-1])
            previous = None
        if "queue reset" in line:
            queued.clear()
            previous = None
        fields = dict(re.findall(r"(\w+)=([^\s]+)", line))
        uid = fields.get("id")
        if not uid:
            continue
        if "queue id=" in line:
            if fields["ok"] == "true":
                queued[uid] = fields
            else:
                errors.append(uid)
                previous = None
        elif "utterance error" in line:
            errors.append(uid)
            previous = None
        elif uid.endswith(":p"):
            previous = None
        elif uid in queued and "utterance start" in line:
            now = int(fields["t"])
            row = queued[uid]
            if startup is None and tap is not None:
                startup = now - tap
            if previous:
                last, end = previous
                if last["id"].split(":")[0] == uid.split(":")[0] and now >= end:
                    key = "same" if last["voice"] == row["voice"] else "changed"
                    gaps[key].append(now - end)
            previous = None
            starts.append(row)
        elif uid in queued and "utterance done" in line:
            row = queued.pop(uid)
            if starts and starts[-1] is row:
                previous = row, int(fields["t"])
    return {"tap_to_start_ms": startup, "callback_gap_ms": gaps,
            "starts": starts, "errors": errors}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--seconds", type=int, default=60)
    parser.add_argument("--adb", default="adb")
    args = parser.parse_args()
    adb = [args.adb, "-s", args.serial]
    samples = []
    with tempfile.TemporaryFile() as log:
        proc = subprocess.Popen([*adb, "logcat", "-T", "1", "-v", "raw",
                                 "AuloudStream:D", "*:S"], stdout=log)
        try:
            deadline = time.monotonic() + args.seconds
            while time.monotonic() < deadline and proc.poll() is None:
                mem = subprocess.check_output(
                    [*adb, "shell", "dumpsys", "meminfo", "app.auloud.player"],
                    text=True, timeout=15,
                )
                match = re.search(r"TOTAL PSS:\s*(\d+)", mem)
                if match:
                    samples.append(int(match[1]))
                time.sleep(3)
        finally:
            proc.terminate()
            proc.wait()
        log.seek(0)
        report = summarize(log.read().decode(errors="replace").splitlines())
    report["player_pss_kb"] = samples
    print(json.dumps(report, indent=2))
    if not report["starts"] or report["errors"]:
        raise SystemExit("Missing speech starts or voice errors. Check the debug APK and capture.")


if __name__ == "__main__":
    main()
