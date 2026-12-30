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

"""Machine commands for book narration and voice discovery."""

import json
import sys
from pathlib import Path

import typer

from audio.narration import Narration
from cli_contract import Failure
from lock import WorkLockError
from workspace import book_dir, safe_join

narration = typer.Typer(add_completion=False, context_settings={"help_option_names": []})


def _work(workspace, book_id):
    work = book_dir(workspace, book_id)
    if safe_join(work, "narration.json") != work / "narration.json":
        raise ValueError("Redirected narration file")
    if not (work / "script.json").is_file():
        raise Failure("draft-missing", "Draft the book first")
    return work


def _input(path):
    return json.loads(sys.stdin.buffer.read() if str(path) == "-" else path.read_bytes())


def _settings(tuning):
    return dict(tuning.payload(), revision=tuning.revision())


@narration.command()
def show(book_id: str, workspace: Path = typer.Option(..., exists=True, file_okay=False)):
    return _settings(Narration.load(_work(workspace, book_id)))


@narration.command()
def matches(
    book_id: str,
    workspace: Path = typer.Option(..., exists=True, file_okay=False),
    rules_file: Path = typer.Option(...),
    chapters: str | None = None,
    pages: str | None = None,
):
    import book_narration

    work = _work(workspace, book_id)
    data = _input(rules_file)
    tuning = Narration.parse({"rules": data} if isinstance(data, list) else data)
    return book_narration.matches(work, tuning, dict(chapters=chapters, pages=pages))


@narration.command("set")
def set_settings(
    book_id: str,
    workspace: Path = typer.Option(..., exists=True, file_okay=False),
    input_path: Path = typer.Option(..., "--input"),
    expected_revision: str = typer.Option(...),
):
    import book_narration

    work = _work(workspace, book_id)
    tuning = Narration.parse(_input(input_path))
    try:
        book_narration.save(work, tuning, expected_revision)
    except book_narration.Conflict as exc:
        raise Failure("conflict", str(exc)) from exc
    except WorkLockError as exc:
        raise Failure("work-lock-held", str(exc)) from exc
    return _settings(tuning)


def voices(
    models_dir: Path = Path("models"),
    engine: str = "kokoro",
    voice: list[str] | None = typer.Option(None),
):
    from tts.voices import PALETTE_VOICES, describe_voice, engine_voice_names

    engine = engine.strip().lower()
    if engine not in ("kokoro", "piper"):
        raise ValueError("Expected kokoro or piper")
    names = engine_voice_names(models_dir, engine)
    source = "archive" if engine == "kokoro" else "discovered"
    if not names and engine == "kokoro":
        names, source = PALETTE_VOICES, "palette"
    names = names or []
    if voice and set(voice).difference(names):
        raise ValueError("Unknown voice in selection")
    return {"voices": [
        dict(describe_voice(name), engine=engine, source=source)
        for name in names if not voice or name in voice
    ]}
