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
import subprocess
import sys

import numpy as np

from audio.narration import Narration
from draft import book_id_for_file, run_draft
from lock import acquire_work_lock
from test_build import _make_epub
from test_cli_contract import MODULE, ROOT, invoke


def test_narration_commands(tmp_path):
    source = _make_epub(tmp_path / "book.epub", ["Alice", "Room"])
    run_draft(source, work_root=tmp_path / ".scribe")
    book, _ = book_id_for_file(source)
    work = tmp_path / ".scribe" / book
    original = (work / "script.json").read_bytes()

    def call(action, *args, data=None, code=0):
        result = subprocess.run(
            [*MODULE, "narration", action, book, "--workspace", str(tmp_path), "--json", *args],
            cwd=ROOT, capture_output=True, input=json.dumps(data).encode(),
        )
        assert result.returncode == code, (result.stdout, result.stderr)
        doc = json.loads(result.stdout)
        assert doc["command"] == "narration"
        return doc["error"]["rule"] if code else doc["data"]

    settings = call("show")
    rules = [{"match": "Alice", "say": "Al iss"}, {"match": "room", "say": "rume"}]
    a, b = call("matches", "--rules-file", "-", "--chapters", "1", data=rules)["counts"]
    assert a["inside"] > 0 and a["outside"] == 0
    assert b["inside"] == 0 and b["outside"] > 0 and b["other_chapters"] == [2]
    assert not (work / "narration.json").exists()
    args = ("set", "--input", "-", "--expected-revision", settings["revision"])
    with acquire_work_lock(work, cmd="test"):
        assert call(*args, data=settings, code=1) == "work-lock-held"
    saved = call(*args, data=dict(profile="natural", rules=rules))
    assert call(*args, data=settings, code=1) == "conflict"
    assert call("show") == saved
    assert Narration.load(work).spoken("Alice") == "Al iss"
    assert (work / "script.json").read_bytes() == original


def test_voice_metadata(tmp_path):
    entry = [sys.executable, "-c", (
        "import scribe.cli as cli, build, sys; build.create_engine = lambda *a: sys.exit(99); cli.main()"
    )]
    args = ["voices", "--json", "--models-dir", str(tmp_path)]
    fallback = invoke(entry, args, 0)["data"]["voices"]
    assert {v["source"] for v in fallback} == {"palette"}
    with (tmp_path / "voices-v1.0.bin").open("wb") as stream:
        np.savez(stream, af_test=[1])
    assert invoke(entry, args, 0)["data"]["voices"] == [
        dict(name="af_test", locale="American", gender="female", engine="kokoro", source="archive")
    ]
    folder = tmp_path / "piper"
    folder.mkdir()
    for suffix in (".onnx", ".onnx.json"):
        (folder / ("en_US-test-low" + suffix)).touch()
    assert invoke(entry, args + ["--engine", "piper"], 0)["data"]["voices"] == [
        dict(name="en_US-test-low", locale="en-US", gender="unknown", engine="piper", source="discovered")
    ]
