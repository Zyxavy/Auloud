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
import os
from pathlib import Path
import subprocess
import sys
import sysconfig

import pytest

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = Path(sysconfig.get_path("scripts")) / ("scribe.exe" if os.name == "nt" else "scribe")
MODULE = [sys.executable, "-m", "scribe"]


def invoke(entry, args, code):
    result = subprocess.run(
        [*entry, *args], cwd=ROOT, capture_output=True,
        env={**os.environ, "PYTHONIOENCODING": "ascii", "FORCE_COLOR": "1"},
    )
    assert result.returncode == code, (result.stdout, result.stderr)
    assert b"\x1b" not in result.stdout
    doc = json.loads(result.stdout.decode("utf-8"))
    assert doc["schema_version"] == 1
    assert doc["ok"] is (code == 0)
    assert doc["warnings"] == []
    return doc


@pytest.mark.parametrize("entry", [[SCRIPT], MODULE, [sys.executable, ROOT / "scribe/cli.py"]])
@pytest.mark.parametrize("first", [True, False])
def test_json_entrypoints(entry, first, tmp_path):
    missing = str(tmp_path / "absent-é")

    def check(args, code, rule=None):
        argv = ["--json", *args] if first else [*args, "--json"]
        doc = invoke(entry, argv, code)
        assert doc["command"] == args[0]
        if rule:
            assert doc["error"]["rule"] == rule
        else:
            assert doc["error"] is None
        return doc

    assert check(["version"], 0)["data"]["version"]
    assert check(["validate", str(tmp_path)], 1, "invalid-bundle")["errors"]
    check(["version", "--bad"], 2, "usage")
    check(["unknown"], 2, "usage")
    assert Path(missing).name in check(["validate", missing], 2, "usage")["error"]["message"]
    report = check(["doctor", "--for", "build", "--models-dir", missing], 1, "model-missing")
    assert report["data"]["profile"] == "build"
    checks = {row["name"]: row["status"] for row in report["data"]["checks"]}
    assert checks["models"] == "FAIL"
    assert "ui" not in checks


def test_capabilities_match_contract():
    contract = (ROOT / "docs/cli-agent-contract.md").read_text(encoding="utf-8")
    expected = json.loads(contract.split("```json")[1].split("```")[0])
    assert invoke(MODULE, ["capabilities", "--json"], 0)["data"] == expected
