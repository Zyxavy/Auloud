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

"""Run with Python from any directory. Only the installed wheel provides scribe."""

import json
import os
from pathlib import Path
import subprocess
import tempfile

project = Path(__file__).resolve().parents[1]
with tempfile.TemporaryDirectory() as temp:
    root = Path(temp)
    env = {**os.environ, "UV_PROJECT_ENVIRONMENT": str(root / "venv")}
    env.pop("PYTHONPATH", None)
    env.pop("VIRTUAL_ENV", None)

    def run(*args):
        subprocess.run(args, check=True, cwd=root, env=env)

    run("uv", "build", str(project), "--wheel", "--out-dir", temp)
    run("uv", "sync", "--project", str(project), "--frozen", "--no-dev", "--no-install-project")
    bin_dir = root / "venv" / ("Scripts" if os.name == "nt" else "bin")
    python = bin_dir / ("python.exe" if os.name == "nt" else "python")
    run("uv", "pip", "install", "--python", str(python), "--no-deps", str(next(root.glob("*.whl"))))
    run(str(python), "-I", "-c", "import importlib.util as u; assert not u.find_spec('fastapi')")
    workspace = root / "books"
    (workspace / ".scribe" / "demo").mkdir(parents=True)
    job = workspace / "jobs" / "one" / "job.json"
    job.parent.mkdir(parents=True)
    job.write_text(json.dumps(dict(id="one", book_id="demo", state="queued")))
    before = job.stat().st_mtime_ns

    def inspect(*args):
        raw = subprocess.check_output(
            [*args, "--workspace", str(workspace), "--json"], cwd=root, env=env
        )
        doc = json.loads(raw)
        assert doc["ok"] and doc["command"] == "books"
        return doc["data"]

    console = bin_dir / ("scribe.exe" if os.name == "nt" else "scribe")
    listed = inspect(console, "books", "list")
    status = inspect(python, "-m", "scribe", "books", "status", "demo")
    assert listed["books"] == [status] and status["reserved"]
    assert job.stat().st_mtime_ns == before
    work = workspace / ".scribe" / "demo"
    (work / "cast.yaml").write_text("narrator: {voice: af_heart, speed: 1.0}")
    (work / "script.json").write_text('{"chapters":[]}')
    for action in ("show", "quotes"):
        raw = subprocess.check_output(
            [console, "cast", action, "demo", "--workspace", workspace, "--json"],
            cwd=root, env=env,
        )
        assert json.loads(raw)["data"]["cast_revision"]
    args = ["demo", "--workspace", str(workspace), "--json"]
    settings = json.loads(subprocess.check_output(
        [console, "narration", "show", *args], cwd=root, env=env
    ))["data"]
    saved = json.loads(subprocess.check_output(
        [console, "narration", "set", *args, "--input", "-", "--expected-revision", settings["revision"]],
        cwd=root, env=env, input=b'{"profile":"natural"}',
    ))
    assert saved["data"]["profile"] == "natural"
    voices = json.loads(subprocess.check_output(
        [python, "-m", "scribe", "voices", "--json"], cwd=root, env=env
    ))
    assert {row["source"] for row in voices["data"]["voices"]} == {"palette"}
    print("Headless wheel passed books, narration and voice discovery")
    import shutil

    golden = project.parent / "spec" / "fixtures" / "scribe-golden"
    book = json.loads((golden / "manifest.json").read_bytes())["id"]
    shutil.copytree(golden, workspace / "bundles" / book)
    (root / "send").write_text(
        'import sys\nassert sys.stdin.buffer.read() == b"012345\\n"\n'
        """print('{"ok":true,"status":"received"}')"""
    )
    sent = json.loads(subprocess.check_output(
        [console, "send", book, "--workspace", workspace, "--address", "127.0.0.1",
         "--pairing-code-stdin", "--native-bin", python, "--json"],
        cwd=root, env=env, input=b"012345",
    ))
    assert sent["data"]["status"] == "received"
    print("Headless wheel passed tablet send with a stub helper")
