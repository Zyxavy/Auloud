import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

import pytest

from test_cli_validate import GOLDEN

CLI = Path(__file__).resolve().parents[1] / "cli.py"
BOOK = json.loads((GOLDEN / "manifest.json").read_bytes())["id"]
ADDRESS = "192.168.0.12:9000"


@pytest.fixture
def workspace(tmp_path):
    source = tmp_path / "bundles" / BOOK
    shutil.copytree(GOLDEN, source)
    # With Python as the native executable, its first argument names this script.
    (tmp_path / "send").write_text("""
import json, os, sys
from pathlib import Path
assert sys.argv[1:] == ["--bundle", str(Path.cwd() / "bundles" / os.environ["BOOK"]),
                        "--address", "192.168.0.12:9000", "--pairing-code-stdin", "--json"]
code = sys.stdin.buffer.read()
assert code == b"012345\\n"
print(code, file=sys.stderr)
Path("called").touch()
mode = os.environ["MODE"]
if mode == "changed":
    (Path(sys.argv[2]) / "extra").touch()
if mode == "bad":
    print(code)
else:
    print(json.dumps(dict(ok=mode != "failure", detail=code.decode(),
                          status="received" if mode in ("exit", "failure", "changed") else mode)))
sys.exit(mode == "exit")
""")
    return tmp_path


def invoke(root, *extra, mode="received", code=b"012345\r\n", book=BOOK, human=False):
    args = [sys.executable, CLI, "send", book, "--workspace", root, "--address", ADDRESS,
            "--pairing-code-stdin", *extra]
    if not human:
        args.append("--json")
    result = subprocess.run(args, cwd=root, capture_output=True, input=code,
                            env={**os.environ, "AULOUD_SCRIBE_RS": sys.executable,
                                 "MODE": mode, "BOOK": BOOK})
    assert b"012345" not in result.stderr + result.stdout
    if human:
        return result
    doc = json.loads(result.stdout)
    assert doc["command"] == "send" and doc["schema_version"] == 1
    assert result.returncode == (0 if doc["ok"] else 2 if doc["error"]["rule"] == "usage" else 1)
    return doc


def test_receipt_replaced_per_destination(workspace):
    for status in ("received", "duplicate", "updated"):
        doc = invoke(workspace, "--bundle", workspace / "bundles" / BOOK, mode=status)
        assert doc["ok"], doc
        receipt, = json.loads((workspace / ".scribe-transfers.json").read_bytes())[BOOK]["receipts"]
        assert receipt["status"] == status and receipt["destination"] == ADDRESS
        assert receipt["revision"] and receipt["bundle_path"] == f"bundles/{BOOK}"
        assert doc["data"] == dict(receipt, book_id=BOOK, current=True)
    assert invoke(workspace, human=True).returncode == 0


@pytest.mark.parametrize("mode", ["bad", "exit", "failure", "copied", "changed"])
def test_unconfirmed(workspace, mode):
    doc = invoke(workspace, mode=mode)
    assert doc["error"]["rule"] == ("conflict" if mode == "changed" else "operational")
    assert (workspace / "called").exists()
    assert not (workspace / ".scribe-transfers.json").exists()


def test_rejected_before_launch(workspace):
    def reject(rule, *args, **kwargs):
        assert invoke(workspace, *args, **kwargs)["error"]["rule"] == rule
        assert not (workspace / "called").exists()

    reject("prerequisite-missing", "--native-bin", workspace / "absent")
    reject("invalid-bundle", "--bundle", "../outside")
    reject("invalid-bundle", "--bundle", f"bundles/{BOOK}", book="other")
    reject("usage", "--pairing-code", "012345")
    assert invoke(workspace, "012345", human=True).returncode == 2
    reject("usage", "--address", "bad:012345")
    for code in (b"", b"012345 ", b"012345\n7", b"01234", "１２３４５６".encode()):
        reject("usage", code=code)
    (workspace / "bundles" / BOOK / "audio" / "ch001.mp3").unlink()
    reject("invalid-bundle")


def test_resolution_order(tmp_path, monkeypatch):
    from cli_send import _native

    name = "scribe-rs.exe" if os.name == "nt" else "scribe-rs"
    sibling = tmp_path / name
    other = tmp_path / "bin" / name
    other.parent.mkdir()
    other.touch(mode=0o755)
    monkeypatch.setenv("PATH", str(other.parent))
    monkeypatch.delenv("AULOUD_SCRIBE_RS", raising=False)
    monkeypatch.setattr(sys, "argv", [str(tmp_path / "scribe")])
    assert _native(None) == other
    sibling.touch()
    assert _native(None) == sibling
    monkeypatch.setenv("AULOUD_SCRIBE_RS", str(other))
    assert _native(None) == other
    assert _native(sibling) == sibling


def test_source_book_receipt(workspace):
    from draft import book_id_for_sha256

    source = workspace / "bundles" / BOOK
    manifest = json.loads((source / "manifest.json").read_bytes())
    manifest["id"] = "12495a75-3e44-4951-8b57-766f298c00d0"
    (source / "manifest.json").write_text(json.dumps(manifest))
    book = book_id_for_sha256(manifest["source"]["sha256"])
    doc = invoke(workspace, "--bundle", f"bundles/{BOOK}", book=book)
    assert doc["ok"], doc
    assert doc["data"]["bundle_id"] == manifest["id"] != book
    assert doc["data"]["book_id"] == book
