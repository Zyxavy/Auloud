# Local LAN voice pack receive

Issue #70 adds `POST /voice-pack` to Player's existing foreground-only Wi-Fi receiver. No models ship with Player, and no permissions or dependencies change.

## Availability

Full Player enables voice pack uploads on supported ARM devices. On `core` builds and unsupported devices, `POST /voice-pack` answers `404 Not Found` before reading the body.

The receiver stays bound only while the **Receive via Wi-Fi** screen is open. Leaving the screen or tapping **Stop** closes the socket.

## Protocol

`POST /voice-pack` shares the same port (`8089`), constant-time `X-Pairing-Code` check, 10-guess lockout (`429`), `X-Sha256` verification, `Content-Length` check (`411`), 2x destination and app-cache free-space check (`507`), and bounded concurrency (`4`) as `POST /bundle`.

Send the six-digit pairing code, SHA-256 hex digest of the zip and byte length in those headers. The multipart file field is `pack`. The receiver limits both the request and extracted data to 128 MiB each and accepts up to 512 zip entries.

Player verifies the files in `Auloud/models/.staging/` before moving them into `Auloud/models/<packId>`. An identical resend succeeds without writing another copy. If a different folder already occupies that path, Player leaves it untouched and refuses the upload.

## Accepted P3 packs

Each upload must contain one verified P3 pack (flat or inside a single top-level directory). Every inference file, every file under `espeak-ng-data/`, and any optional upstream metadata file present in the zip must match the digests below. Extra models, unexpected files, empty directories, path traversal, and duplicate paths fail with `400`.

| Pack ID | Model file | Model SHA-256 |
| --- | --- | --- |
| `vits-piper-en_US-lessac-medium` | `en_US-lessac-medium.onnx` | `4ba07d8549906668ee855fd9abf9faf66c5db74742712ff026a159f7277fca9f` |
| `kitten-nano-en-v0_8-fp32` | `model.fp32.onnx` | `2174dbf67b58b7b50d7b65294f89c2c53c172834533519b853c579879a04cc22` |

Both packs share the verified `espeak-ng-data/` tree (355 files, 17,991,651 bytes, canonical SHA-256 `4fe5efbea8825c8efbbf21f2a8edc02595f1584f38426253106e418fab29021a`). See [P3 model provenance](player-p3.md#model-provenance) for upstream archive digests and license terms.

## Send a local pack from a PC

Obtain and verify one P3 pack locally (for example `logs/p3/packs/piper` or `logs/p3/packs/nano-fp32`), open **Receive via Wi-Fi** on the tablet, and run the Python 3 standard-library example below.

```python
import hashlib
import http.client
import io
import os
import sys
import zipfile


def zip_pack(pack_dir: str) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for root, dirs, files in os.walk(pack_dir):
            dirs.sort()
            for name in sorted(files):
                full = os.path.join(root, name)
                rel = os.path.relpath(full, pack_dir).replace(os.sep, "/")
                zf.write(full, arcname=rel)
    return buf.getvalue()


def send_pack(host: str, port: int, code: str, pack_dir: str) -> None:
    payload = zip_pack(pack_dir)
    digest = hashlib.sha256(payload).hexdigest()
    boundary = "auloud-voice-pack-boundary"
    head = (
        f"--{boundary}\r\n"
        'Content-Disposition: form-data; name="pack"; filename="voice-pack.zip"\r\n'
        "Content-Type: application/zip\r\n\r\n"
    ).encode("utf-8")
    tail = f"\r\n--{boundary}--\r\n".encode("utf-8")
    body = head + payload + tail

    conn = http.client.HTTPConnection(host, port, timeout=300)
    try:
        conn.request(
            "POST",
            "/voice-pack",
            body=body,
            headers={
                "Content-Type": f"multipart/form-data; boundary={boundary}",
                "Content-Length": str(len(body)),
                "X-Pairing-Code": code,
                "X-Sha256": digest,
            },
        )
        resp = conn.getresponse()
        print(resp.status, resp.read().decode("utf-8", errors="replace"))
    finally:
        conn.close()


if __name__ == "__main__":
    # Usage: python send_voice_pack.py <tablet-ip> <6-digit-code> <local-pack-dir>
    send_pack(sys.argv[1], 8089, sys.argv[2], sys.argv[3])
```

A successful upload prints `200 {"ok":true,"packId":"...","title":"..."}`. Resending the same pack prints `200` with `"duplicate":true`.
