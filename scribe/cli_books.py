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

"""Machine commands for workspace inspection and folder transfer."""

from pathlib import Path

import typer

from workspace import book_snapshots, check_book_id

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


def transfer(
    book_id: str,
    workspace: Path = typer.Option(..., exists=True, file_okay=False),
    destination: Path = typer.Option(...),
    bundle: Path | None = typer.Option(None),
    force: bool = typer.Option(False, "--force"),
):
    from cli_contract import Failure
    from folder_transfer import transfer_bundle

    check_book_id(book_id)
    source = bundle or Path("bundles") / book_id
    if source.is_absolute():
        source = source.relative_to(workspace.resolve())
    try:
        target, revision, errors = transfer_bundle(
            workspace, str(source), str(destination), force=force, book_id=book_id
        )
    except FileExistsError as exc:
        raise Failure("exists", str(exc)) from exc
    except ValueError as exc:
        rule = next((r for r in ("bad-destination", "path-traversal") if f": {r}:" in str(exc)), "bad-bundle")
        raise Failure(rule, str(exc)) from exc
    if errors:
        raise Failure("verify-failed", errors[0]["message"], errors=errors)
    return {"book_id": book_id, "destination": str(target), "revision": revision, "verified": True}
