"""Upload a synthetic book to the isolated Player receiver over LAN or an ADB tunnel."""

import argparse
import hashlib
import io
import ipaddress
import json
import random
import re
import secrets
import subprocess
import time
from http.client import HTTPConnection
from pathlib import Path
from zipfile import ZipFile, ZipInfo

PACKAGE = "app.auloud.player.packbench"
BOUNDARY = "auloud-p9-boundary"
HEAD = (
    f'--{BOUNDARY}\r\nContent-Disposition: form-data; name="bundle"; filename="bundle.zip"\r\n'
    "Content-Type: application/zip\r\n\r\n"
).encode()
TAIL = f"\r\n--{BOUNDARY}--\r\n".encode()


def fixture():
    root = Path(__file__).resolve().parents[2] / "spec/fixtures/valid-bundle"
    data = io.BytesIO()
    rng = random.Random(74)
    with ZipFile(data, "w") as output:
        for file in sorted(root.rglob("*")):
            if file.is_file():
                # Only exercise transport and import. The placeholder audio is never played.
                body = rng.randbytes(4 * 1024**2) if file.suffix == ".mp3" else file.read_bytes()
                output.writestr(ZipInfo(file.relative_to(root).as_posix()), body)
    return data.getvalue()


def upload(address, port, code, data, digest, kib):
    client = HTTPConnection(address, port, timeout=30)
    try:
        start = time.perf_counter_ns()
        client.putrequest("POST", "/bundle")
        client.putheader("Content-Length", str(len(HEAD) + len(data) + len(TAIL)))
        client.putheader("Content-Type", f"multipart/form-data; boundary={BOUNDARY}")
        client.putheader("X-Pairing-Code", code)
        client.putheader("X-Sha256", digest)
        client.putheader("Connection", "close")
        client.endheaders(HEAD)
        view = memoryview(data)
        size = kib * 1024
        for offset in range(0, len(data), size):
            client.send(view[offset : offset + size])
        client.send(TAIL)
        sent = time.perf_counter_ns()
        with client.getresponse() as response:
            body = json.loads(response.read())
            elapsed = time.perf_counter_ns() - start
            if (
                response.status != 200
                or not body["ok"]
                or body.get("duplicate")
                or body.get("updated")
            ):
                raise ValueError(body)
        return {"buffer_kib": kib, "send_ns": sent - start, "total_ns": elapsed}
    finally:
        client.close()


def measure(serial, tunnel):
    adb = ["adb", "-s", serial]

    def command(*args):
        return subprocess.check_output([*adb, *args], timeout=15, text=True).strip()

    address = "127.0.0.1"
    if not tunnel:
        wlan = command("shell", "ip", "-4", "addr", "show", "wlan0")
        address = re.search(r"inet ([0-9.]+)/", wlan)[1]
        if not ipaddress.ip_address(address).is_private:
            raise ValueError("Expected a private Wi-Fi address")
    data = fixture()
    digest = hashlib.sha256(data).hexdigest()
    command("shell", "run-as", PACKAGE, "mkdir", "-p", "cache")
    subprocess.run(
        [*adb, "exec-in", "run-as", PACKAGE, "sh", "-c", "cat > cache/p9.zip"],
        input=data,
        timeout=45,
        check=True,
    )
    code = f"{secrets.randbelow(1000000):06}"
    args = [
        *adb,
        "shell",
        "am",
        "instrument",
        "-w",
        "-e",
        "sha256",
        digest,
        "-e",
        "pairing",
        code,
        "-e",
        "class",
        "app.auloud.player.TransferDeviceTest",
        f"{PACKAGE}.test/androidx.test.runner.AndroidJUnitRunner",
    ]
    with subprocess.Popen(args, stdout=subprocess.PIPE, text=True) as runner:

        def read(marker):
            for line in runner.stdout:
                if marker in line:
                    return line.split(marker, 1)[1].strip()
            raise ValueError(f"Missing instrumentation output: {marker}")

        forwarded = None
        try:
            local = [json.loads(read("P9_LOCAL ")) for _ in range(21)]
            port = int(read("P9_PORT "))
            if tunnel:
                forwarded = command("forward", "tcp:0", f"tcp:{port}")
                port = int(forwarded)
            sizes = [8, 32, 64, 128]
            order = [8]
            for i in range(5):
                order.extend(reversed(sizes) if i % 2 else sizes)
            rows = []
            for trial, kib in enumerate(order):
                if (local[trial]["trial"], local[trial]["buffer_kib"]) != (trial, kib):
                    raise ValueError("Inconsistent receipt schedule")
                time.sleep(0.3)
                row = upload(address, port, code, data, digest, kib)
                row.update(json.loads(read("P9_UPLOAD ")))
                if row["trial"] != trial or row["total_ns"] <= row["receipt_ns"]:
                    raise ValueError(row)
                rows.append(row)
            read("OK (1 test)")
            return {
                "transport": "adb" if tunnel else "wifi",
                "zip_bytes": len(data),
                "sha256": digest,
                "local_warmup": local[0],
                "local": local[1:],
                "warmup": rows[0],
                "rows": rows[1:],
            }
        finally:
            if forwarded:
                command("forward", "--remove", f"tcp:{forwarded}")
            if runner.poll() is None:
                runner.terminate()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--tunnel", action="store_true")
    args = parser.parse_args()
    print(json.dumps(measure(args.serial, args.tunnel), indent=2))
