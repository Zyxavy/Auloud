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

"""Machine commands for offline cast review."""

import hashlib
import json
import sys
from pathlib import Path

import typer

from cast_edit import (
    CastConflictError,
    CastPatchError,
    cast_state,
    mutate_cast,
    shaped_validation_errors,
)
from cast_review import COMMENT_WARNING, build_cast_stats, narration_lines, quote_page
from cli_contract import Failure, Result
from draft_store import read_script
from lock import WorkLockError
from text.dialogue_cast import iter_draft_quotes
from workspace import book_dir, safe_join

cast = typer.Typer(add_completion=False, context_settings={"help_option_names": []})


def snapshot(workspace, book_id):
    work = book_dir(workspace, book_id)
    state = cast_state(work)
    with safe_join(work, "script.json").open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    return (
        state,
        read_script(work),
        dict(book_id=book_id, cast_revision=state.revision, draft_revision=digest),
    )


@cast.command()
def show(book_id: str, workspace: Path = typer.Option(..., exists=True, file_okay=False)):
    state, script, data = snapshot(workspace, book_id)
    rows, minor, total, low = build_cast_stats(
        state.cast, iter_draft_quotes(script), narration_lines(script)
    )
    data.update(
        cast=state.cast,
        stats=rows,
        minor=minor,
        quotes_total=total,
        low_confidence_total=low,
        validation=shaped_validation_errors(state.cast),
        has_comments=state.has_comments,
    )
    return Result(data, [COMMENT_WARNING] if state.has_comments else [])


@cast.command()
def quotes(
    book_id: str,
    workspace: Path = typer.Option(..., exists=True, file_okay=False),
    confidence: str = "all",
    eligible: bool = typer.Option(False, "--eligible"),
    speaker: str = "",
    search: str = "",
    with_context: bool = typer.Option(False, "--with-context"),
    page: int = typer.Option(1, min=1),
    per_page: int = typer.Option(100, min=1, max=500),
):
    if confidence not in ("low", "all"):
        raise typer.BadParameter("confidence must be low or all")
    state, script, data = snapshot(workspace, book_id)
    data.update(
        quote_page(
            script,
            state.cast,
            book_id,
            confidence,
            page,
            per_page,
            speaker,
            search,
            eligible=eligible,
            with_context=with_context,
        )
    )
    data["candidate_speaker_ids"] = sorted(state.cast.get("characters") or {})
    return data


@cast.command()
def patch(
    book_id: str,
    workspace: Path = typer.Option(..., exists=True, file_okay=False),
    ops_file: Path = typer.Option(...),
    expected_revision: str = typer.Option(...),
    dry_run: bool = typer.Option(False, "--dry-run"),
    preview_impact: bool = typer.Option(False, "--preview-impact"),
):
    raw = sys.stdin.buffer.read() if str(ops_file) == "-" else ops_file.read_bytes()
    ops = json.loads(raw)
    impact = {} if preview_impact else None
    try:
        before, after = mutate_cast(
            workspace,
            book_id,
            ops=ops,
            expected_revision=expected_revision,
            dry_run=dry_run,
            impact=impact,
        )
    except CastConflictError as exc:
        raise Failure("conflict", str(exc)) from exc
    except WorkLockError as exc:
        raise Failure("work-lock-held", str(exc)) from exc
    except CastPatchError as exc:
        raise Failure(
            "draft-missing" if exc.rule == "draft-missing" else "operational",
            str(exc),
            errors=[exc.shaped()],
        ) from exc
    data = dict(
        book_id=book_id,
        dry_run=dry_run,
        cast=after.cast,
        cast_revision=before.revision if dry_run else after.revision,
        impact=impact,
    )
    return Result(data, [COMMENT_WARNING] if before.has_comments else [])
