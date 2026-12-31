# Auloud Scribe: turns ebooks into multi-voice audiobooks (PC tool).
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

"""Validate workspace exports and delegate tablet delivery to scribe-rs."""

import ipaddress
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

import typer

from cli_contract import Failure
from folder_transfer import _iter_source_files, _linked, export_metadata
from transfer_records import TABLET_STATUSES, write_transfer_record
from workspace import check_book_id, safe_join


def _native(explicit: Path | None) -> Path:
    configured = explicit or os.environ.get("AULOUD_SCRIBE_RS")
    if configured:
        return Path(configured).absolute()
    name = "scribe-rs.exe" if os.name == "nt" else "scribe-rs"
    sibling = Path(sys.argv[0]).absolute().with_name(name)
    if sibling.is_file():
        return sibling
    found = shutil.which(name)
    if not found:
        raise Failure("prerequisite-missing", "Install scribe-rs or specify --native-bin")
    return Path(found).absolute()


def _export(root: Path, book_id: str, bundle: Path | None):
    from bundle.validate import validate_bundle
    from draft import book_id_for_sha256

    try:
        check_book_id(book_id)
        relative = bundle or Path("bundles") / book_id
        if relative.is_absolute():
            relative = relative.relative_to(root)
        source = safe_join(root, relative)
        if source == root or source != root / relative or ".." in relative.parts:
            raise ValueError
        _iter_source_files(source)
        revision = export_metadata(source)["revision"]
        if not revision or not validate_bundle(source).ok:
            raise ValueError
        manifest = json.loads((source / "manifest.json").read_bytes())
        sha = manifest.get("source", {}).get("sha256", "")
        if manifest["id"] != book_id and not (
            re.fullmatch("[a-fA-F0-9]{64}", sha) and book_id_for_sha256(sha) == book_id
        ):
            raise ValueError
        return source, manifest["id"], revision
    except (OSError, ValueError, TypeError, KeyError, AttributeError) as exc:
        raise Failure("invalid-bundle", "Expected a valid workspace export for this book") from exc


def send(
    book_id: str,
    workspace: Path = typer.Option(..., exists=True, file_okay=False),
    address: str = typer.Option(...),
    pairing_code_stdin: bool = typer.Option(False, "--pairing-code-stdin"),
    bundle: Path | None = typer.Option(None),
    native_bin: Path | None = typer.Option(None),
):
    """Send a validated bundle to a tablet using a six-digit code on stdin."""
    host, sep, port = address.partition(":")
    try:
        ipaddress.IPv4Address(host)
        if sep and not (re.fullmatch("[0-9]{1,5}", port) and 0 < int(port) <= 65535):
            raise ValueError
    except ValueError:
        raise typer.BadParameter("Expected IP[:port]") from None
    if not pairing_code_stdin:
        raise typer.BadParameter("Use --pairing-code-stdin")
    stream = sys.stdin.buffer
    code = stream.readline(9) if stream.isatty() else stream.read(9)
    if not re.fullmatch(rb"[0-9]{6}(?:\r?\n)?", code):
        raise typer.BadParameter("Expected six ASCII digits on stdin")

    root = workspace.resolve()
    source, bundle_id, revision = _export(root, book_id, bundle)
    native = _native(native_bin)
    try:
        result = subprocess.run(
            [native, "send", "--bundle", source, "--address", address,
             "--pairing-code-stdin", "--json"],
            input=code[:6] + b"\n", capture_output=True,
        )
    except OSError as exc:
        raise Failure("prerequisite-missing", "Cannot start scribe-rs. Check --native-bin") from exc
    try:
        reply = json.loads(result.stdout)
    except ValueError:
        reply = None
    if (result.returncode or not isinstance(reply, dict) or reply.get("ok") is not True
            or reply.get("status") not in TABLET_STATUSES):
        raise Failure("operational", "Tablet delivery was not confirmed")
    if export_metadata(source)["revision"] != revision:
        raise Failure("conflict", "Export changed during send")
    if any(_linked(root / name) for name in (".scribe-transfers.json", ".scribe-transfers.tmp")):
        raise Failure("operational", "Unsafe receipt path")
    receipt = write_transfer_record(root, book_id, {
        "bundle_path": source.relative_to(root).as_posix(), "bundle_id": bundle_id,
        "revision": revision, "destination": address, "status": reply["status"],
    })
    return {"book_id": book_id, **receipt, "current": True}
