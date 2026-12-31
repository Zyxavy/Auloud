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

"""Public rendering results and single-finding speech review."""

import json
import shutil
from dataclasses import asdict
from enum import Enum
from pathlib import Path
from uuid import UUID

import typer


def fail(ctx, message):
    if ctx.obj == "json":
        from cli_contract import Failure

        raise Failure("operational", message)
    typer.echo(message, err=True)
    raise typer.Exit(1)


def draft_data(result):
    return dict(
        source_book_id=result.book_id, title=result.title, work_dir=str(result.work_dir),
        chapters=len(result.chapters), total_sentences=result.total_sentences,
        total_words=result.total_words, drops=len(result.drops),
    )


def selection(result):
    return dict(
        source_book_id=result.work_dir.name, bundle_id=result.book_id, title=result.title,
        work_dir=str(result.work_dir), selected_chapters=result.selected_chapters,
        source_chapters_total=result.source_chapters_total, is_range=result.is_range,
        page_resolution=result.page_resolution,
    )


def plan_data(result):
    return dict(
        **selection(result), plan=True, cached_chapters=result.cached_chapters,
        to_render_chapters=result.to_render_chapters, cached_sentences=result.cached_sentences,
        to_render_sentences=result.to_render_sentences, estimated_seconds=result.estimated_seconds,
        total_audio_ms_cached=result.total_audio_ms_cached, rtf_used=result.rtf_used,
    )


def build_data(result):
    return dict(
        **selection(result), plan=False, bundle=str(result.bundle_dir),
        rendered=result.rendered, skipped=result.skipped, failed=result.failed,
        omitted_sentences=result.omitted_sentences, total_sentences=result.total_sentences,
        total_audio_ms=result.total_audio_ms, cache_hits=result.cache_hits,
        cache_misses=result.cache_misses,
    )


def inspect_data(result, speakers):
    data = dict(
        bundle_id=result.book_id, bundle=str(result.bundle_dir), title=result.title,
        author=result.author, total_duration_ms=result.total_duration_ms,
        render_state=result.render_state, audio_format=result.audio_format,
        chapters=[asdict(chapter) for chapter in result.chapters], speakers=result.speakers,
    )
    if speakers:
        data.update(speaker_ms=result.speaker_ms, speaker_low=result.speaker_low)
    return data


class Action(str, Enum):
    list = "list"
    clip = "clip"
    accept = "accept"
    retry = "retry"


def review(
    ctx: typer.Context,
    action: Action,
    book_id: UUID,
    finding_id: str | None = typer.Argument(None),
    workspace: Path = typer.Option(..., "--workspace"),
    work_dir: Path | None = typer.Option(None, "--work-dir"),
    out: Path | None = typer.Option(None, "--out"),
):
    """List pending speech or clip, accept or retry one current finding."""
    from audio import review as speech

    if (finding_id is None) != (action == Action.list):
        raise typer.BadParameter("Only list takes no finding ID")
    if (out is not None) != (action == Action.clip):
        raise typer.BadParameter("Only clip requires --out")
    root = work_dir or workspace / ".scribe"
    work = root / str(book_id)
    data = {"source_book_id": str(book_id)}
    try:
        if not work.is_dir() or not work.resolve().is_relative_to(root.resolve()):
            raise ValueError("Unknown book")
        if action == Action.list:
            data["findings"] = [
                {**{key: row[key] for key in (
                    "id", "chapter", "sid", "text", "failure", "reasons", "retried"
                )}, "actions": ["clip", "accept"] + ([] if row["retried"] else ["retry"])}
                for row in speech.findings(work)
            ]
        elif action == Action.clip:
            speech.lookup(work, finding_id)
            source = speech.preview_path(work, finding_id)
            if not source.resolve().is_relative_to(work.resolve()):
                raise ValueError("Invalid speech preview")
            with source.open("rb") as src, out.open("xb") as dest:
                shutil.copyfileobj(src, dest)
            data.update(id=finding_id, clip=str(out))
        else:
            speech.decide(work, finding_id, action.value)
            data.update(id=finding_id, action=action.value)
    except (ValueError, OSError) as exc:
        fail(ctx, str(exc))
    if ctx.obj == "json":
        return data
    typer.echo(json.dumps(data, indent=2))
