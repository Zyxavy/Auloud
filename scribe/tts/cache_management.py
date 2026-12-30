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

"""Workspace inventory and oldest-first eviction of sentence audio."""

from __future__ import annotations

import logging
import math
import os
import re
import sqlite3
import stat
import time
from collections import defaultdict
from dataclasses import dataclass, field
from pathlib import Path

from lock import PRUNE_COMMAND, WorkLockError, acquire_work_lock, work_lock_held
from tts import packed_cache

_LOOSE = re.compile(r"[0-9a-f]{64}\.flac")
_GIB = 1024**3
_LOG = logging.getLogger(__name__)


@dataclass(frozen=True)
class Entry:
    cache: Path
    key: str
    size: int
    used: float
    packed: bool


@dataclass
class Inventory:
    entries: list[Entry] = field(default_factory=list)
    disk_bytes: int = 0
    locked: set[Path] = field(default_factory=set)
    errors: list[str] = field(default_factory=list)


def _plain(path: Path) -> os.stat_result | None:
    try:
        info = path.lstat()
    except FileNotFoundError:
        return None
    if getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT:
        return None
    if stat.S_ISDIR(info.st_mode) or (stat.S_ISREG(info.st_mode) and info.st_nlink == 1):
        return info
    return None


def _directory(path: Path) -> bool:
    info = _plain(path)
    return info is not None and stat.S_ISDIR(info.st_mode)


def _safe_tree(path: Path) -> bool:
    return all(_directory(part) for part in reversed((path, *path.parents)))


def _safe_database(cache: Path) -> bool:
    for suffix in ("", "-wal", "-shm", "-journal"):
        path = cache / (packed_cache.DB_NAME + suffix)
        if suffix and not os.path.lexists(path):
            continue
        info = _plain(path)
        if info is None or not stat.S_ISREG(info.st_mode):
            return False
    return True


def _loose(path: Path) -> Entry | None:
    info = _plain(path)
    if info and stat.S_ISREG(info.st_mode):
        return Entry(path.parent, path.stem, info.st_size, info.st_mtime, False)
    return None


def _packed_entries(cache: Path) -> list[Entry]:
    entries = []
    for key, size, used in packed_cache.entries(cache):
        if (
            not isinstance(key, str)
            or not isinstance(size, int)
            or not isinstance(used, (int, float))
            or not math.isfinite(used)
        ):
            raise sqlite3.DataError("invalid packed cache metadata")
        entries.append(Entry(cache, key, size, used, True))
    return entries


def inventory(root: Path) -> Inventory:
    result = Inventory()
    root = root.absolute()
    if not _safe_tree(root):
        return result
    for book in root.iterdir():
        cache = book / "cache"
        try:
            if not _directory(book) or not _directory(cache):
                continue
            if work_lock_held(book):
                result.locked.add(cache)
            for path in cache.iterdir():
                if _LOOSE.fullmatch(path.name) and (entry := _loose(path)):
                    result.entries.append(entry)
                    result.disk_bytes += entry.size
            if _safe_database(cache):
                result.disk_bytes += packed_cache.disk_bytes(cache)
                result.entries.extend(_packed_entries(cache))
        except (OSError, sqlite3.Error) as exc:
            result.errors.append(f"{cache}: {exc}")
    return result


def _evict(cache: Path, selected: list[Entry]) -> int:
    removed = 0
    if not _safe_tree(cache.parent):
        return 0
    with acquire_work_lock(cache.parent, cmd=PRUNE_COMMAND):
        if not _safe_tree(cache):
            return 0
        # A render could have completed since the inventory. Keep refreshed entries.
        packed = {item for item in selected if item.packed}
        if packed and _safe_database(cache):
            keys = [item.key for item in _packed_entries(cache) if item in packed]
            if keys:
                removed += packed_cache.evict(cache, keys)
        for item in selected:
            if not item.packed:
                path = cache / f"{item.key}.flac"
                if _loose(path) == item:
                    path.unlink()
                    removed += 1
    return removed


def _limit(max_gb: float | None) -> int:
    if max_gb is None:
        max_gb = float(os.getenv("SCRIBE_CACHE_MAX_GB", "5"))
    if not math.isfinite(max_gb * _GIB) or max_gb < 0:
        raise ValueError("cache limit must be finite and nonnegative")
    return int(max_gb * _GIB)


@dataclass
class CacheReport:
    loose: int
    packed: int
    disk_bytes: int
    limit_bytes: int
    locked_books: list[str]
    initially_locked: int
    problems: list[str]
    remaining_bytes: int
    dry_run: bool
    would_remove: int = 0
    estimated_reclaim_bytes: int = 0
    removed: int = 0
    reclaimed_bytes: int = 0


def inspect_cache(
    root: Path,
    *,
    prune: bool = False,
    max_gb: float | None = None,
    older_than_days: float | None = None,
    dry_run: bool = False,
    packed_only: bool = False,
) -> CacheReport:
    age_only = older_than_days is not None and max_gb is None
    limit = _limit(max_gb)
    cutoff = math.inf
    if older_than_days is not None:
        if not math.isfinite(older_than_days) or older_than_days < 0:
            raise ValueError("age must be finite and nonnegative")
        cutoff = time.time() - older_than_days * 86400
    before = inventory(root)
    packed = sum(item.packed for item in before.entries)
    result = CacheReport(
        loose=len(before.entries) - packed, packed=packed, disk_bytes=before.disk_bytes,
        limit_bytes=limit, locked_books=sorted(cache.parent.name for cache in before.locked),
        initially_locked=len(before.locked),
        problems=before.errors, remaining_bytes=before.disk_bytes, dry_run=dry_run,
    )
    remaining = before.disk_bytes
    if prune:
        selected: dict[Path, list[Entry]] = defaultdict(list)
        candidates = before.entries if age_only or remaining > limit else []
        for item in sorted(candidates, key=lambda e: (e.used, e.cache, e.key)):
            if not age_only and remaining <= limit:
                break
            if (
                item.used >= cutoff
                or item.cache in before.locked
                or (packed_only and not item.packed)
            ):
                continue
            selected[item.cache].append(item)
            remaining -= item.size
        if dry_run:
            result.would_remove = sum(map(len, selected.values()))
            result.estimated_reclaim_bytes = before.disk_bytes - remaining
            remaining = max(0, remaining)
        else:
            for cache, items in selected.items():
                try:
                    result.removed += _evict(cache, items)
                except WorkLockError:
                    result.locked_books.append(cache.parent.name)
                except (OSError, sqlite3.Error) as exc:
                    result.problems.append(f"{cache}: {exc}")
            after = inventory(root) if selected else before
            remaining = after.disk_bytes
            result.reclaimed_bytes = before.disk_bytes - remaining
            result.problems.extend(error for error in after.errors if error not in result.problems)
    result.remaining_bytes = remaining
    return result


def report(root: Path, *, prune: bool = False, **options) -> str:
    result = inspect_cache(root, prune=prune, **options)
    lines = [
        f"{result.loose} loose, {result.packed} packed, {result.disk_bytes} bytes, "
        f"{result.initially_locked} locked books",
        *result.problems,
        *(f"Skipped locked book {book}" for book in result.locked_books[result.initially_locked:]),
    ]
    if prune:
        if result.dry_run:
            lines.append(
                f"Would remove {result.would_remove} entries, estimated reclaim "
                f"{result.estimated_reclaim_bytes} bytes"
            )
        else:
            lines.append(
                f"Removed {result.removed} entries, reclaimed {result.reclaimed_bytes} bytes"
            )
    remaining, limit = result.remaining_bytes, result.limit_bytes
    lines.append(
        f"{remaining} bytes remaining, {max(0, remaining - limit)} bytes over {limit} byte limit"
    )
    return "\n".join(lines)


def enforce_budget(work_root: Path) -> None:
    """Best effort after a packed render. Never evict legacy audio automatically."""
    if os.getenv("SCRIBE_CACHE_FORMAT") != "sqlite16":
        return
    try:
        summary = report(Path(work_root), prune=True, packed_only=True)
    except (OSError, ValueError, TypeError, sqlite3.Error) as exc:
        _LOG.warning("Cache budget skipped: %s", exc)
    else:
        _LOG.debug("%s", summary)
