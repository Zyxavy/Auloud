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

from dataclasses import asdict
from pathlib import Path

import typer

from cli_contract import Result


def _export_result(result):
    skipped = result.skipped_chapters
    warnings = [f"Skipped {skipped} incomplete chapters"] if skipped else []
    return Result({
        "path": str(result.path),
        "chapter_count": result.chapter_count,
        "skipped_chapters": skipped,
    }, warnings)


def _cache_result(root, **options):
    from tts.cache_management import inspect_cache

    report = inspect_cache(root, **options)
    warnings = [f"Locked book: {book}" for book in report.locked_books]
    return Result(asdict(report), warnings + report.problems)


def register_reports(machine: typer.Typer) -> None:
    export = typer.Typer()
    cache = typer.Typer()
    machine.add_typer(export, name="export")
    machine.add_typer(cache, name="cache")

    @machine.command("qc")
    def qc(
        bundle: Path = typer.Argument(..., exists=True, file_okay=False, readable=True),
        model: str = "tiny",
        threshold: float = 0.15,
        output: Path | None = typer.Option(None, "--output", "-o"),
    ):
        from qc import run_qc

        result = run_qc(bundle, model=model, threshold=threshold, output_path=output)
        return Result({
            "path": str(result.output_path),
            "summary": result.report["summary"],
        }, result.warnings)

    @machine.command("export-m4b")
    @export.command("m4b")
    def m4b(
        bundle: Path = typer.Argument(..., exists=True, file_okay=False, readable=True),
        output: Path | None = typer.Option(None, "--output", "-o"),
        title: str | None = None,
        author: str | None = None,
        narrator: str | None = None,
    ):
        from export.m4b import export_m4b

        return _export_result(export_m4b(
            bundle, output=output, title=title, author=author, narrator=narrator,
        ))

    @machine.command("export-audacity")
    @export.command("audacity")
    def audacity(
        bundle: Path = typer.Argument(..., exists=True, file_okay=False, readable=True),
        output: Path | None = typer.Option(None, "--output", "-o"),
    ):
        from export.audacity import export_audacity

        return _export_result(export_audacity(bundle, output=output))

    @cache.command("stats")
    def stats(work_dir: Path = typer.Option(Path(".scribe"), "--work-dir")):
        return _cache_result(work_dir)

    @cache.command("prune")
    def prune(
        work_dir: Path = typer.Option(Path(".scribe"), "--work-dir"),
        max_gb: float | None = typer.Option(None, "--max-gb", min=0),
        older_than_days: float | None = typer.Option(None, "--older-than-days", min=0),
        dry_run: bool = False,
    ):
        return _cache_result(
            work_dir, prune=True, max_gb=max_gb, older_than_days=older_than_days, dry_run=dry_run,
        )
