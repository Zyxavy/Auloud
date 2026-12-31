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

"""Confined workspace paths and read-only snapshots."""

import hashlib
import json
import os
import re
import stat
import time
import urllib.parse
from functools import lru_cache
from pathlib import Path, PurePath, PureWindowsPath
from typing import Any

from lock import work_lock_held


def strip_extended_prefix(text: str | Path) -> str:
    """Drop a Win32 extended-length prefix (comparison helper, no FS touch).

    ``Path.resolve()`` may return the ``\\\\?\\`` form from one call and
    the plain form from the next depending on what exists at call time
    (concurrent first-time directory creation), so prefix-sensitive
    comparisons must strip it first. ``\\\\?\\UNC\\`` maps back to ``\\\\``.
    """
    raw = str(text)
    if raw.startswith("\\\\?\\UNC\\"):
        return "\\\\" + raw[len("\\\\?\\UNC\\") :]
    if raw.startswith("\\\\?\\"):
        return raw[len("\\\\?\\") :]
    return raw


def safe_join(root: Path | str, *parts: str | Path) -> Path:
    """Join ``parts`` onto ``root`` and refuse escapes (``path-traversal``).

    Decodes one layer of URL-encoding first (so ``%2e%2e`` cannot smuggle
    ``..`` past the checks when a caller passes a raw URL segment; the
    framework already decodes once for route params), then rejects absolute
    paths, Windows drive specs (``C:...``), UNC prefixes
    (``\\\\\\\\server``) and ADS colons (``file:stream``) up front, then
    resolves and requires the result to stay at or under the resolved root.
    ``..`` segments that resolve back inside are allowed; anything escaping
    raises ``ValueError`` shaped ``{file, rule, message}`` with rule
    ``path-traversal`` (never a raw traceback at the API layer).
    """
    root_path = Path(root)
    original = "/".join(str(p) for p in parts) if parts else "."
    decoded: list[str] = []
    for part in parts:
        text = str(part).replace("\x00", "")
        if not text:
            continue
        text = urllib.parse.unquote(text)
        if not text:
            continue
        decoded.append(text)
    for text in decoded:
        if PurePath(text).is_absolute() or PureWindowsPath(text).is_absolute():
            raise ValueError(f"{original}: path-traversal: absolute path rejected")
        if PureWindowsPath(text).drive or text.startswith("\\\\"):
            raise ValueError(f"{original}: path-traversal: drive/UNC path rejected")
        if ":" in text:
            raise ValueError(f"{original}: path-traversal: ADS/colon path rejected")
    candidate = root_path
    for text in decoded:
        candidate = candidate / text
    base = root_path.resolve()
    resolved = candidate.resolve()
    # Compare prefix-stripped forms: Windows resolve() can return the
    # extended-length form for one call and the plain form for the next
    # (concurrent first-time directory creation), which must never read
    # as an escape.
    try:
        base_cmp = Path(strip_extended_prefix(base))
        res_cmp = Path(strip_extended_prefix(resolved))
        inside = res_cmp == base_cmp or res_cmp.is_relative_to(base_cmp)
    except (OSError, ValueError):
        inside = False
    if not inside:
        raise ValueError(f"{original}: path-traversal: escapes workspace root")
    return resolved


#: Source suffixes listed as books (lowercase compare).
SOURCE_SUFFIXES = frozenset({".epub", ".pdf"})
#: Directory parts never descended into for source scan.
SKIP_DIR_PARTS = frozenset(
    {
        ".scribe",
        "bundles",
        "jobs",
        "models",
        "logs",
        ".git",
        ".venv",
        "__pycache__",
        "node_modules",
        "source",
    }
)

#: Book-id path guard (UUIDs pass; traversal/absolute/drive shapes never do).
_ID_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]*")


def check_book_id(book_id: str) -> str:
    """Validate a book id path segment (raises ``path-traversal`` when bad).

    Shape is ``{file, rule, message}`` with rule ``path-traversal`` (never
    a raw traceback at the API layer). Dots alone, slashes, backslashes,
    colons and drive specs are all rejected; UUIDs and similar tokens pass.
    """
    text = str(book_id or "")
    if not text or text in (".", ".."):
        raise ValueError(f"{text}: path-traversal: bad book id")
    if "/" in text or "\\" in text or ":" in text:
        raise ValueError(f"{text}: path-traversal: bad book id")
    if (
        not _ID_RE.fullmatch(text)
        or text.endswith(".")
        or re.fullmatch(r"CON|PRN|AUX|NUL|(?:COM|LPT)[1-9]", text.split(".")[0], re.I)
    ):
        raise ValueError(f"{text}: path-traversal: bad book id")
    return text


def _scan_directory(folder: str, name: str) -> bool:
    if name.startswith(".") or name.lower() in SKIP_DIR_PARTS:
        return False
    if os.name == "nt":
        try:
            attributes = os.lstat(os.path.join(folder, name)).st_file_attributes
            return not (attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT)
        except OSError:
            return False
    return True


def find_source_files(workspace: Path | str) -> list[Path]:
    """Source EPUB/PDF files under ``workspace`` (sorted, confined skips).

    Recursive, but never descends into :data:`SKIP_DIR_PARTS` or hidden
    dirs, so bundle-internal ``source/book.epub`` copies and the work
    folders themselves never appear as books.
    """
    found = set()
    for folder, dirs, files in os.walk(workspace):
        dirs[:] = [d for d in dirs if _scan_directory(folder, d)]
        for name in files:
            path = Path(folder) / name
            if path.suffix.lower() in SOURCE_SUFFIXES and path.is_file() and not path.is_symlink():
                found.add(path.resolve())
    return sorted(found)


@lru_cache(maxsize=4096)
def _source_identity(path: Path, size: int, mtime_ns: int) -> tuple[str, str]:
    from draft import book_id_for_file

    return book_id_for_file(path)


def _book_id_for_source(path: Path) -> tuple[str, str] | None:
    try:
        stat = path.stat()
        return _source_identity(path, stat.st_size, stat.st_mtime_ns)
    except (ImportError, OSError):
        return None


def read_job_file(path: Path) -> dict[str, Any] | None:
    for _ in range(5):
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
            break
        except OSError:
            time.sleep(0.02)
            continue
        except ValueError:
            return None
    else:
        return None
    return data if isinstance(data, dict) else None


ACTIVE_STATES = frozenset({"queued", "running", "paused"})


def book_dir(workspace: Path, book_id: str, work_dir: Path | None = None) -> Path:
    check_book_id(book_id)
    if work_dir is not None and work_dir.is_absolute():
        try:
            work_dir = work_dir.relative_to(workspace.resolve())
        except ValueError:
            raise ValueError("path-traversal: work directory outside workspace") from None
    if work_dir is not None and (
        ".." in PureWindowsPath(urllib.parse.unquote(str(work_dir))).parts
        or PureWindowsPath(work_dir).root
    ):
        raise ValueError("path-traversal: invalid work directory")
    work = safe_join(workspace, work_dir if work_dir is not None else Path(".scribe") / book_id)
    if (
        work_dir is not None
        and work.parent == safe_join(workspace, ".scribe")
        and work.name != book_id
    ):
        raise ValueError("path-traversal: work directory belongs to a different book")
    if work_dir is None and work != workspace.resolve() / ".scribe" / book_id:
        raise ValueError("path-traversal: redirected book directory")
    if work == workspace.resolve():
        raise ValueError("path-traversal: expected a book directory")
    for name in ("cast.yaml", "script.json", "script_meta.json"):
        if safe_join(work, name) != work / name:
            raise ValueError("path-traversal: redirected book file")
    return work


def job_snapshots(workspace: Path) -> dict[str, list[dict]]:
    jobs: dict[str, list[dict]] = {}
    root = safe_join(workspace, "jobs")
    if root.is_dir():
        for folder in sorted(root.iterdir()):
            path = safe_join(root, folder.name, "job.json")
            if not path.is_file():
                continue
            job = read_job_file(path)
            if not job or not isinstance(job.get("book_id"), str):
                continue
            entry = {
                key: job.get(key) if isinstance(job.get(key), str) else None
                for key in ("id", "kind", "state")
            }
            entry["reserved"] = entry["state"] in ACTIVE_STATES
            jobs.setdefault(os.path.normcase(job["book_id"]), []).append(entry)
    return jobs


def book_snapshots(workspace: Path, book_id: str | None = None, work_dir: Path | None = None):
    root = workspace.resolve()
    jobs = job_snapshots(root)
    sources = {}
    if book_id is not None:
        check_book_id(book_id)
    if work_dir is None:
        for path in find_source_files(root):
            identity = _book_id_for_source(path)
            if identity:
                sources[identity[0]] = path.relative_to(root).as_posix()
    if book_id is None:
        base = safe_join(root, ".scribe")
        ids = set(sources)
        if base.is_dir():
            ids.update(
                p.name
                for p in base.iterdir()
                if _ID_RE.fullmatch(p.name)
                and p.name not in {"jobs", "voice-samples"}
                and p.is_dir()
            )
    else:
        ids = {book_id}
    result = []
    for key in sorted(ids):
        work = book_dir(root, key, work_dir)
        if not work.is_dir() and key not in sources and os.path.normcase(key) not in jobs:
            raise FileNotFoundError(f"Unknown book {key}")
        cast = work / "cast.yaml"
        records = jobs.get(os.path.normcase(key), [])
        result.append(
            {
                "book_id": key,
                "work_dir": work.relative_to(root).as_posix(),
                "source_file": sources.get(key),
                "script_present": (work / "script.json").is_file(),
                "cast_revision": hashlib.sha256(cast.read_bytes()).hexdigest()
                if cast.is_file()
                else None,
                "locked": work_lock_held(work),
                "reserved": any(job["reserved"] for job in records),
                "jobs": records,
            }
        )
    return result
