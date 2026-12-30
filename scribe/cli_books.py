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

"""Machine commands for read-only workspace inspection."""

from pathlib import Path

import typer

from workspace import book_snapshots

books = typer.Typer(add_completion=False, context_settings={"help_option_names": []})


@books.command("list")
def list_books(workspace: Path = typer.Option(..., exists=True, file_okay=False)):
    return {"books": book_snapshots(workspace)}


@books.command("status")
def status(
    book_id: str,
    workspace: Path = typer.Option(..., exists=True, file_okay=False),
    work_dir: Path | None = typer.Option(None),
):
    return book_snapshots(workspace, book_id, work_dir)[0]
