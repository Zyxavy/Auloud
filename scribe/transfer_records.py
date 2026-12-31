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

"""Workspace delivery receipts shared by desktop and CLI."""

import json
import logging
from datetime import datetime, timezone
from pathlib import Path
from threading import Lock
from typing import Any

#: Workspace transfer-record filename (next to ``jobs/``, never committed).
TRANSFERS_FILENAME = ".scribe-transfers.json"

logger = logging.getLogger(__name__)


def _now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def transfers_path(workspace: Path | str) -> Path:
    """``<workspace>/.scribe-transfers.json`` (may be absent)."""
    return Path(workspace).resolve() / TRANSFERS_FILENAME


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
