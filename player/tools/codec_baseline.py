"""Compare synthetic codec payloads on localhost. No Player bundle is published."""

import argparse
import hashlib
import io
import json
import random
import subprocess
import tempfile
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from statistics import median
from threading import Thread
from time import perf_counter_ns
from zipfile import ZipFile, ZipInfo

# Experimental rows measure transport cost only. Keep the bundle contract unchanged.
CODECS = [
    ("mp3", "libmp3lame", 64),
    ("m4a", "aac", 64),
    ("m4a", "aac", 32),
    ("opus", "libopus", 32),
    ("opus", "libopus", 24),
]


def run(*args):
    return subprocess.run(args, check=True, stdout=subprocess.PIPE, timeout=90).stdout


def encode(directory, seconds, ext, encoder, rate):
    path = directory / f"{rate}.{ext}"
    run(
        "ffmpeg",
        "-v",
        "error",
        "-f",
        "lavfi",
        "-i",
        "anoisesrc=color=pink:sample_rate=24000:seed=74:duration=" + str(seconds),
        "-ac",
        "1",
        "-c:a",
        encoder,
        "-b:a",
        f"{rate}k",
        path,
    )
    info = json.loads(
        run(
            "ffprobe",
            "-v",
            "error",
            "-select_streams",
            "a:0",
            "-show_entries",
            "stream=codec_name,channels,sample_rate:packet=size",
            "-of",
            "json",
            path,
        )
    )
    (stream,) = info["streams"]
    expected = {"m4a": "aac", "mp3": "mp3", "opus": "opus"}[ext]
    sizes = {int(packet["size"]) for packet in info["packets"]}
    if (
        stream["codec_name"] != expected
        or stream["channels"] != 1
        or int(stream["sample_rate"]) != (48000 if ext == "opus" else 24000)
        or min(sizes) <= 0
        or (ext == "mp3" and max(sizes) - min(sizes) > 1)
    ):
        raise ValueError(f"Unexpected stream {path.name}")
    decoded = run(
        "ffmpeg",
        "-v",
        "error",
        "-xerror",
        "-i",
        path,
        "-ar",
        "24000",
        "-f",
        "s16le",
        "-",
    )
    if abs(len(decoded) / 48 - seconds * 1000) > 50 or not any(decoded):
        raise ValueError(f"Invalid audio {path.name}")
    return path.read_bytes()


class Receiver(BaseHTTPRequestHandler):
    def do_POST(self):
        self.connection.settimeout(10)
        size = int(self.headers["Content-Length"])
        content = self.rfile.read(size)
        valid = (
            len(content) == size and hashlib.sha256(content).hexdigest() == self.headers["X-Sha256"]
        )
        self.send_response(204 if valid else 409)
        self.end_headers()

    def log_message(self, *args):
        pass


def transfer(server, payload):
    headers = {"X-Sha256": hashlib.sha256(payload).hexdigest()}
    client = HTTPConnection(*server.server_address, timeout=10)
    try:
        start = perf_counter_ns()
        client.request("POST", "/payload", payload, headers)
        with client.getresponse() as response:
            if response.status != 204:
                raise ValueError(f"Transfer failed: {response.status}")
        return (perf_counter_ns() - start) / 1e6
    finally:
        client.close()


def benchmark(seconds=60, source_bytes=524288):
    if not 1 <= seconds <= 600 or not 1 <= source_bytes <= 16 * 1024**2:
        raise ValueError("Invalid fixture size")
    source = random.Random(74).randbytes(source_bytes)
    rows = []
    payloads = []
    with tempfile.TemporaryDirectory() as tmp:
        for ext, encoder, rate in CODECS:
            audio = encode(Path(tmp), seconds, ext, encoder, rate)
            for include in (False, True):
                data = io.BytesIO()
                with ZipFile(data, "w") as archive:
                    archive.writestr(ZipInfo("audio/ch001." + ext), audio)
                    if include:
                        archive.writestr(ZipInfo("source/book.bin"), source)
                payload = data.getvalue()
                payloads.append(payload)
                rows.append(
                    {
                        "format": ext,
                        "kbps": rate,
                        "source": include,
                        "audio_bytes": len(audio),
                        "zip_bytes": len(payload),
                        "transfer_ms": [],
                    }
                )
    with HTTPServer(("127.0.0.1", 0), Receiver) as server:
        worker = Thread(target=server.serve_forever, daemon=True)
        worker.start()
        try:
            transfer(server, payloads[0])
            for trial in range(5):
                order = range(len(rows))
                for i in reversed(order) if trial % 2 else order:
                    rows[i]["transfer_ms"].append(transfer(server, payloads[i]))
        finally:
            server.shutdown()
            worker.join()
    for row in rows:
        row["median_ms"] = median(row["transfer_ms"])
    return {"seconds": seconds, "source_bytes": source_bytes, "rows": rows}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seconds", type=int, default=60)
    print(json.dumps(benchmark(parser.parse_args().seconds), indent=2))
