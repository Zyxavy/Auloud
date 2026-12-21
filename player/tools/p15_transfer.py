"""Send bench_p15.py bundles to the isolated Core package over private Wi-Fi."""

import argparse
import hashlib
import ipaddress
import json
import re
import secrets
import subprocess
import time
from pathlib import Path

from transfer_trial import PACKAGE, upload


def schedule():
    for pair in range(6):
        policies = ["included", "omitted"] if pair % 2 else ["omitted", "included"]
        codecs = ["mp3", "opus"] if pair % 2 else ["opus", "mp3"]
        for policy in policies if pair else ["included"]:
            for codec in codecs:
                yield pair, policy, codec


def check_import(host, row, trial, policy, codec):
    expected = {
        "trial": trial,
        "policy": policy,
        "codec": codec,
        "book_id": host["book_id"],
        "source_sha256": host["source_sha256"],
    }
    measured = row["pre_registration_ns"] + row["registration_ns"]
    if (
        any(row[key] != value for key, value in expected.items())
        or not 0 < row["send_ns"] < row["total_ns"]
        or min(row["pre_registration_ns"], row["registration_ns"]) <= 0
        or not measured <= row["receipt_ns"] < row["total_ns"]
    ):
        raise ValueError(f"Invalid transfer for {expected}: {row}")


def measure(serial, root):
    host = json.loads((root / "host.json").read_text(encoding="utf-8"))
    trials = list(schedule())
    adb = ["adb", "-s", serial]
    wlan = subprocess.check_output(
        [*adb, "shell", "ip", "-4", "addr", "show", "wlan0"], timeout=15, text=True
    )
    match = re.search(r"inet ([0-9.]+)/", wlan)
    if not match or not ipaddress.IPv4Address(match[1]).is_private:
        raise ValueError("Expected a private wlan0 IPv4 address")
    code = f"{secrets.randbelow(1000000):06}"
    args = [
        *adb,
        "shell",
        "am",
        "instrument",
        "-w",
        "-e",
        "uploads",
        str(len(trials)),
        "-e",
        "pairing",
        code,
        "-e",
        "class",
        "app.auloud.player.P15TransferTest",
        f"{PACKAGE}.test/androidx.test.runner.AndroidJUnitRunner",
    ]
    with subprocess.Popen(args, stdout=subprocess.PIPE, text=True) as runner:

        def read(marker):
            for line in runner.stdout:
                if marker in line:
                    return line.split(marker, 1)[1].strip()
            raise ValueError(f"Missing instrumentation output: {marker}")

        rows = []
        try:
            port = int(read("P15_PORT "))
            for trial, (pair, policy, codec) in enumerate(trials):
                data = (root / f"{codec}-{policy}.zip").read_bytes()
                digest = hashlib.sha256(data).hexdigest()
                time.sleep(0.3)
                row = upload(match[1], port, code, data, digest, 32)
                row.update(json.loads(read("P15_UPLOAD ")))
                check_import(host, row, trial, policy, codec)
                row.update(pair=pair, zip_bytes=len(data), sha256=digest)
                rows.append(row)
            read("OK (1 test)")
        finally:
            if runner.poll() is None:
                runner.terminate()
    return {"transport": "wifi", "warmup": rows[:2], "rows": rows[2:]}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument(
        "--root", type=Path, default=Path(__file__).resolve().parents[2] / "logs/p15"
    )
    args = parser.parse_args()
    result = measure(args.serial, args.root)
    output = args.root / "wifi.json"
    output.write_text(json.dumps(result, indent=2), encoding="utf-8")
    print(output)
