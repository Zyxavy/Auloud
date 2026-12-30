# Auloud Scribe - turns ebooks into multi-voice audiobooks (PC tool).
# Copyright (C) 2026 Zyxavy
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU Affero General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
# GNU Affero General Public License for more details.
#
# You should have received a copy of the GNU Affero General Public License
# along with this program.  If not, see <https://www.gnu.org/licenses/>.

import json
import sys
from pathlib import Path

import pytest

import cli
import qc
from lock import acquire_work_lock
from tts import packed_cache

GOLDEN = Path(__file__).resolve().parents[2] / "spec" / "fixtures" / "scribe-golden"


@pytest.fixture
def invoke(monkeypatch, capsysbinary):
    def run(*args, code=0):
        monkeypatch.setattr(sys, "argv", ["scribe", *map(str, args), "--json"])
        with pytest.raises(SystemExit) as exit_info:
            cli.main()
        captured = capsysbinary.readouterr()
        assert exit_info.value.code == code, captured
        doc = json.loads(captured.out)
        assert doc["schema_version"] == 1
        assert doc["ok"] is (code == 0)
        return doc

    return run


@pytest.fixture
def export_tree(tmp_path):
    root = tmp_path / "workspace"
    src = root / "bundles" / "demo"
    src.mkdir(parents=True)
    (src / "manifest.json").write_text('{"id":"demo"}')
    (src / "chapter").write_bytes(b"new")
    return root, src, tmp_path / "usb"


def test_verified_transfer(invoke, export_tree):
    root, src, dest = export_tree
    args = ["transfer", "demo", "--workspace", root, "--destination"]
    assert invoke(*args, root / "inside", code=1)["error"]["rule"] == "bad-destination"
    assert invoke(*args, dest)["data"]["verified"]
    target = dest / "demo" / "chapter"
    assert target.read_bytes() == b"new"
    target.write_bytes(b"old")
    assert invoke(*args, dest, code=1)["error"]["rule"] == "exists"
    assert target.read_bytes() == b"old"
    assert invoke(*args, dest, "--bundle", src, "--force")["data"]["verified"]
    assert target.read_bytes() == b"new"


@pytest.mark.parametrize("failure", ["verify", "swap"])
def test_transfer_rollback(invoke, export_tree, monkeypatch, failure):
    import folder_transfer

    root, src, dest = export_tree
    target = dest / "demo"
    target.mkdir(parents=True)
    (target / "chapter").write_bytes(b"old")
    if failure == "verify":
        copy = folder_transfer.copy_bundle_with_hashes

        def corrupt(source, staging, **kwargs):
            copy(source, staging, **kwargs)
            (staging / "chapter").write_bytes(b"bad")

        monkeypatch.setattr(folder_transfer, "copy_bundle_with_hashes", corrupt)
    else:
        replace = Path.replace

        def fail_publish(path, to):
            if to == target and path.parent.name.startswith(".tmp-"):
                raise OSError("swap failed")
            return replace(path, to)

        monkeypatch.setattr(Path, "replace", fail_publish)
    result = invoke("transfer", "demo", "--workspace", root, "--destination", dest, "--force", code=1)
    assert result["error"]["rule"] == ("verify-failed" if failure == "verify" else "operational")
    assert list(dest.iterdir()) == [target]
    assert (target / "chapter").read_bytes() == b"old"


def test_transfer_rejects_link(invoke, export_tree):
    root, src, dest = export_tree
    outside = root.parent / "private"
    outside.mkdir()
    (outside / "secret").write_bytes(b"private")
    link = src / "linked"
    if sys.platform == "win32":
        import _winapi

        _winapi.CreateJunction(str(outside), str(link))
    else:
        link.symlink_to(outside, target_is_directory=True)
    result = invoke("transfer", "demo", "--workspace", root, "--destination", dest, code=1)
    assert result["error"]["rule"] == "path-traversal"
    assert not dest.exists()


@pytest.mark.parametrize("name", ["m4b", "audacity"])
@pytest.mark.parametrize("alias", [True, False])
def test_export(invoke, tmp_path, name, alias):
    args = [f"export-{name}"] if alias else ["export", name]
    output = tmp_path / ("book.m4b" if name == "m4b" else "book.zip")
    doc = invoke(*args, GOLDEN, "-o", output)
    assert output.stat().st_size > 0
    assert doc["data"] == {"path": str(output), "chapter_count": 2, "skipped_chapters": 0}
    assert doc["warnings"] == []


def test_qc(invoke, tmp_path, monkeypatch):
    monkeypatch.setattr(qc, "load_model", lambda name: object())
    (tmp_path / "manifest.json").write_text('{"chapters":[{"index":1}]}')
    output = tmp_path / "report.json"
    doc = invoke("qc", tmp_path, "-o", output)
    summary = json.loads(output.read_text())["summary"]
    assert summary["chapters"] == 1
    assert doc["data"] == {"path": str(output), "summary": summary}
    assert doc["warnings"]


def test_cache(invoke, tmp_path):
    def loose(book):
        cache = tmp_path / book / "cache"
        cache.mkdir(parents=True)
        path = cache / ("a" * 64 + ".flac")
        path.write_bytes(b"audio")
        return path

    free, busy = loose("free"), loose("busy")
    (busy.parent / packed_cache.DB_NAME).write_bytes(b"broken database")
    root = ["--work-dir", tmp_path]
    prune = ["cache", "prune", *root, "--max-gb", "0"]
    with acquire_work_lock(busy.parent.parent, cmd="build"):
        stats = invoke("cache", "stats", *root)
        assert stats["data"]["loose"] == 2
        assert stats["data"]["locked_books"] == ["busy"]
        assert stats["data"]["problems"] and stats["warnings"]
        preview = invoke(*prune, "--dry-run")["data"]
        assert preview["would_remove"] == 1
        assert preview["estimated_reclaim_bytes"] == 5
        assert preview["removed"] == preview["reclaimed_bytes"] == 0
        assert free.read_bytes() == busy.read_bytes() == b"audio"
        actual = invoke(*prune)["data"]
        assert actual["removed"] == 1
        assert actual["reclaimed_bytes"] == 5
        assert not free.exists() and busy.exists()


def test_errors(invoke, tmp_path):
    assert invoke("export", "m4b", tmp_path, code=1)["error"]["rule"] == "operational"
    assert invoke("cache", "prune", "--max-gb", "-1", code=2)["error"]["rule"] == "usage"
