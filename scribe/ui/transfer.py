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

"""Slice 6 UI8: Validate and Transfer helpers (pure, stdlib only).

Validate runs INLINE in the request (no job): ``validate_bundle`` ffprobes
every chapter, which is seconds on real books (stub 2-chapter measures
~3 ms; a real 1-chapter build validates in ~4 s per D-048, so even a
20-chapter novel stays well under 30 s). A job would add FIFO, SSE and
pause machinery for no benefit; the read-only probe seam
(:func:`bundle.validate.validate_bundle` ``probe`` param) is injected via
``app.state.validate_probe`` so tests never need ffprobe.

Transfer copies one bundle dir to a user-chosen destination OUTSIDE the
workspace by design (a USB stick or folder the tablet can read). Only the
SOURCE side is confined via ``safe_join``; the destination is validated as
an absolute path on a real drive (relative, ``..``, NUL and shell
metachars rejected). Copies run in a background thread as a ``transfer``
job with the same ``job.json`` shape as builds (polled via
``GET /api/jobs/{id}`` for bytes progress), then verified size + sha256
per file. A transfer record (destination, time, manifest id, verification
outcome) lives in ``<workspace>/.scribe-transfers.json``. Tablet receipts are separate from folder verification.

Drives use stdlib ``ctypes`` only (``GetLogicalDrives`` +
``GetDriveTypeW`` on Windows; no ``wmic``, no subprocess, no new
dependency). ``open_folder`` calls ``os.startfile`` on Windows only and
fails cleanly elsewhere; it is always behind a token-guarded POST.
"""

from __future__ import annotations

from folder_transfer import copy_bundle_with_hashes, export_metadata, validate_destination, verify_transfer
import json
import logging
from threading import Lock
import os
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable

#: Workspace transfer-record filename (next to ``jobs/``, never committed).
TRANSFERS_FILENAME = ".scribe-transfers.json"

logger = logging.getLogger(__name__)

def _now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def transfers_path(workspace: Path | str) -> Path:
    """``<workspace>/.scribe-transfers.json`` (may be absent)."""
    return Path(workspace).resolve() / TRANSFERS_FILENAME


def list_drives() -> list[dict[str, Any]]:
    """Detected removable drives (Windows only, stdlib ``ctypes`` only).

    Uses ``GetLogicalDrives`` (bitmask) plus ``GetDriveTypeW`` per letter
    and returns only ``DRIVE_REMOVABLE`` (2) entries as
    ``{path, removable}`` with a trailing backslash (``E:\\``). No
    ``wmic``, no subprocess, no new dependency. Non-Windows or any
    ``ctypes`` failure returns ``[]`` (the typed path stays available).
    """
    if os.name != "nt":
        return []
    try:
        import ctypes  # noqa: PLC0415 -- local import keeps import time light

        kernel32 = ctypes.windll.kernel32  # type: ignore[attr-defined]
        mask = int(kernel32.GetLogicalDrives())
    except Exception:
        return []
    # DRIVE_REMOVABLE = 2 (floppy/USB); fixed = 3, remote = 4, cdrom = 5.
    drives: list[dict[str, Any]] = []
    try:
        for letter in range(26):
            if not (mask & (1 << letter)):
                continue
            root = f"{chr(65 + letter)}:\\"
            try:
                dtype = int(kernel32.GetDriveTypeW(root))
            except Exception:
                continue
            if dtype == 2:
                drives.append({"path": root, "removable": True})
    except Exception:
        return drives
    return sorted(drives, key=lambda d: str(d.get("path", "")))


def read_transfers(workspace: Path | str) -> dict[str, Any]:
    """All transfer records (never raises; corrupt means ``{}``)."""
    path = transfers_path(workspace)
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}
    return data if isinstance(data, dict) else {}


def get_transfer_record(workspace: Path | str, book_id: str) -> dict[str, Any] | None:
    """Record for ``book_id``, or None (never raises)."""
    records = read_transfers(workspace)
    entry = records.get(str(book_id))
    return dict(entry) if isinstance(entry, dict) else None


def _save_records(root: Path, records: dict[str, Any]) -> None:
    """Write every transfer record atomically (tmp + replace); raises OSError."""
    path = root / TRANSFERS_FILENAME
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".tmp")
    try:
        tmp.write_text(json.dumps(records, sort_keys=True, indent=2) + "\n", encoding="utf-8")
        tmp.replace(path)
    except OSError as exc:
        logger.warning("Could not save transfer records: %s", exc)
        raise


_record_lock = Lock()
TABLET_STATUSES = ("received", "updated", "duplicate")


def write_transfer_record(
    workspace: Path | str, book_id: str, record: dict[str, Any]
) -> dict[str, Any]:
    stored = {**record, "time": record.get("time") or _now_iso()}
    with _record_lock:
        records = read_transfers(workspace)
        previous = records.get(book_id)
        if not isinstance(previous, dict):
            previous = {}
        receipts = previous.get("receipts", [])
        tablet = stored.get("status") in TABLET_STATUSES
        entry = previous if tablet else stored
        if tablet or stored.get("verified"):
            receipt = {key: stored.get(key) for key in (
                "bundle_path", "bundle_id", "revision", "destination", "time"
            )}
            receipt["status"] = stored["status"] if tablet else "copied"
            receipts = [r for r in receipts if not (
                r["bundle_path"] == receipt["bundle_path"]
                and r["bundle_id"] == receipt["bundle_id"]
                and r["destination"] == receipt["destination"]
                and (r["status"] in TABLET_STATUSES) == tablet
            )]
            receipts.append(receipt)
        records[book_id] = {**entry, "receipts": receipts}
        _save_records(Path(workspace), records)
    return receipt if tablet else stored


def delete_transfer_record(workspace: Path | str, book_id: str) -> bool:
    with _record_lock:
        records = read_transfers(workspace)
        if book_id not in records:
            return False
        del records[book_id]
        _save_records(Path(workspace), records)
        return True


def folder_record(record: dict[str, Any] | None) -> dict[str, Any] | None:
    if isinstance(record, dict) and "destination" in record:
        return {k: v for k, v in record.items() if k != "receipts"}
    return None


def is_on_tablet(record: dict[str, Any] | None, bundles: list[dict[str, Any]]) -> bool:
    """Attach matching receipts and report whether all exports reached a tablet."""
    receipts = record.get("receipts", []) if isinstance(record, dict) else []
    delivered = []
    for bundle in bundles:
        bundle["receipts"] = [
            {**r, "current": bool(bundle["revision"] and r["revision"] == bundle["revision"])}
            for r in receipts
            if r["bundle_id"] == bundle["id"] and r["bundle_path"] == bundle["path"]
        ]
        delivered.append(any(
            r["current"] and r["status"] in TABLET_STATUSES for r in bundle["receipts"]
        ))
    return bool(delivered) and all(delivered)


def open_folder(path_str: str, *, opener: Callable[[str], None] | None = None) -> str:
    """Open ``path_str`` in the OS file manager (Windows only).

    Calls ``os.startfile`` (or the injected ``opener`` in tests) and
    returns the path. Raises ``ValueError`` shaped
    ``path: open-unsupported: ...`` on non-Windows and
    ``path: bad-destination: ...`` when missing or not a folder (a file would
    otherwise be launched in its default app). Callers put this behind a
    token-guarded POST (server-side open is a state change).
    """
    text = str(path_str or "").strip()
    if not text:
        raise ValueError("folder: bad-destination: nothing to open")
    target = Path(text)
    if not target.is_dir():
        raise ValueError(f"{text}: bad-destination: not an existing folder")
    if opener is not None:
        opener(str(target))
        return str(target)
    if os.name != "nt":
        raise ValueError(f"{text}: open-unsupported: folder opening needs Windows (path: {target})")
    try:
        os.startfile(str(target))  # type: ignore[attr-defined]
    except Exception as exc:
        raise ValueError(f"{text}: open-unsupported: cannot open folder: {exc}") from exc
    return str(target)


__all__ = [
    "TRANSFERS_FILENAME",
    "copy_bundle_with_hashes",
    "get_transfer_record",
    "is_on_tablet",
    "list_drives",
    "open_folder",
    "read_transfers",
    "transfers_path",
    "validate_destination",
    "verify_transfer",
    "write_transfer_record",
]
