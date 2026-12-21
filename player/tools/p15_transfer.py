"""Send bench_p15.py bundles to the isolated Core package over private Wi-Fi or USB ADB."""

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

RFC1918 = tuple(
    map(ipaddress.IPv4Network, ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"))
)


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


def measure(serial, root, transport="wifi", *, playback=False):
    host = json.loads((root / "host.json").read_text(encoding="utf-8"))
    trials = [trial for trial in schedule() if not playback or trial[0] == 1]
    adb = ["adb", "-s", serial]

    def command(*args):
        return subprocess.check_output([*adb, *args], timeout=15, text=True).strip()

    if transport == "wifi":
        wlan = command("shell", "ip", "-4", "addr", "show", "wlan0")
        match = re.search(r"inet ([0-9.]+)/", wlan)
        address = ipaddress.IPv4Address(match[1]) if match else None
        if not address or not any(address in network for network in RFC1918):
            raise ValueError("Expected an RFC 1918 wlan0 IPv4 address")
    elif transport == "usb":
        address = "127.0.0.1"
    else:
        raise ValueError(f"Unknown transport: {transport}")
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
        *(["-e", "playback", "true"] if playback else []),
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
        forwarded = None
        try:
            port = int(read("P15_PORT"))
            if transport == "usb":
                forwarded = int(command("forward", "tcp:0", f"tcp:{port}"))
                port = forwarded
            for trial, (pair, policy, codec) in enumerate(trials):
                data = (root / f"{codec}-{policy}.zip").read_bytes()
                digest = hashlib.sha256(data).hexdigest()
                time.sleep(0.3)
                row = upload(str(address), port, code, data, digest, 32)
                row.update(json.loads(read("P15_UPLOAD")))
                check_import(host, row, trial, policy, codec)
                if playback and row.get("playback_targets_ms") != [
                    60000,
                    900000,
                    1794000,
                ]:
                    raise ValueError(f"Missing or incorrect playback targets: {row}")
                row.update(pair=pair, zip_bytes=len(data), sha256=digest)
                rows.append(row)
            read("OK (1 test)")
        finally:
            try:
                if forwarded is not None:
                    command("forward", "--remove", f"tcp:{forwarded}")
            finally:
                if runner.poll() is None:
                    runner.terminate()
    warmups = 0 if playback else 2
    return {"transport": transport, "warmup": rows[:warmups], "rows": rows[warmups:]}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--transport", choices=("wifi", "usb"), default="wifi")
    parser.add_argument(
        "--playback",
        action="store_true",
        help="Check playback after each of four imports",
    )
    parser.add_argument(
        "--root", type=Path, default=Path(__file__).resolve().parents[2] / "logs/p15"
    )
    args = parser.parse_args(argv)
    result = measure(args.serial, args.root, args.transport, playback=args.playback)
    suffix = "-playback" if args.playback else ""
    output = args.root / f"{args.transport}{suffix}.json"
    output.write_text(json.dumps(result, indent=2), encoding="utf-8")
    print(output)


if __name__ == "__main__":
    main()
