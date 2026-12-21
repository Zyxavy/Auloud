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

"""Per-book SQLite storage for the opt-in PCM16 speech cache."""

from __future__ import annotations

import sqlite3
import time
from contextlib import closing
from pathlib import Path

DB_NAME = "speech.sqlite3"


def store(cache_dir: Path, blobs: list[tuple[str, bytes]]) -> None:
    """Publish a complete frame. Workers encode before taking the write lock."""
    now = time.time()
    with closing(sqlite3.connect(cache_dir / DB_NAME, timeout=10)) as db:
        db.execute("PRAGMA auto_vacuum=INCREMENTAL")
        db.execute("PRAGMA journal_mode=WAL").fetchone()
        db.execute(
            "CREATE TABLE IF NOT EXISTS speech ("
            "key TEXT PRIMARY KEY, used REAL NOT NULL, flac BLOB NOT NULL)"
        )
        with db:
            db.executemany(
                "INSERT OR REPLACE INTO speech VALUES (?, ?, ?)",
                ((key, now, data) for key, data in blobs),
            )


def read(cache_dir: Path, key: str) -> bytes | None:
    path = cache_dir / DB_NAME
    if not path.is_file():
        return None
    with closing(sqlite3.connect(path, timeout=10)) as db:
        row = db.execute("SELECT used, flac FROM speech WHERE key=?", (key,)).fetchone()
        if row is None:
            return None
        used, data = row
        # Coalesce repeated hits during planning, synthesis and assembly.
        now = time.time()
        if now - used >= 3600:
            with db:
                db.execute("UPDATE speech SET used=? WHERE key=? AND used=?", (now, key, used))
        return data


def entries(cache_dir: Path) -> list[tuple[str, int, float]]:
    """List keys, encoded sizes and Unix access times without creating sidecars."""
    path = cache_dir / DB_NAME
    if not path.is_file():
        return []
    uri = path.absolute().as_uri() + "?mode=ro"
    wal = cache_dir / (DB_NAME + "-wal")
    if not wal.is_file() or not wal.stat().st_size:
        uri += "&immutable=1"
    elif not (cache_dir / (DB_NAME + "-shm")).is_file():
        raise sqlite3.OperationalError("speech cache needs WAL recovery")
    with closing(sqlite3.connect(uri, uri=True, timeout=10)) as db:
        return db.execute("SELECT key, length(flac), used FROM speech").fetchall()


def disk_bytes(cache_dir: Path) -> int:
    size = 0
    for suffix in ("", "-wal", "-shm"):
        try:
            size += (cache_dir / (DB_NAME + suffix)).stat().st_size
        except FileNotFoundError:
            pass
    return size


def evict(cache_dir: Path, keys: list[str]) -> int:
    """Reclaim free pages while the caller holds the book lock."""
    path = cache_dir / DB_NAME
    if not path.is_file():
        return 0
    with closing(sqlite3.connect(path, timeout=10)) as db:
        with db:
            deleted = db.executemany(
                "DELETE FROM speech WHERE key=?", ((key,) for key in keys)
            ).rowcount
        # SQLite yields one empty row per freed page. Drain without building
        # a list proportional to the number of gigabytes being reclaimed.
        for _ in db.execute("PRAGMA incremental_vacuum"):
            pass
        db.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()
        return deleted
