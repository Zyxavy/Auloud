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

"""Verified folder publication shared by desktop jobs and headless transfers."""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import shutil
import stat
import tempfile
from typing import Any, Callable

from workspace import safe_join

#: Copy chunk size (1 MiB; progress updates per chunk).
_COPY_CHUNK = 1024 * 1024

#: Shell metacharacters rejected in typed destinations (we never shell out,
#: so this is defense in depth; ``:`` is allowed for the ``C:\\`` drive
#: prefix and spaces/dashes/dots in names are allowed).
_SHELL_CHARS = frozenset({";", "&", "|", "$", "`", "<", ">", '"'})


def _is_within(child: Path, parent: Path) -> bool:
    """True when ``child`` is ``parent`` or sits under it (case-aware)."""
    try:
        child_parts = os.path.normcase(str(child.resolve()))
        parent_parts = os.path.normcase(str(parent.resolve()))
        return os.path.commonpath([child_parts, parent_parts]) == parent_parts
    except ValueError:
        # Different drives (``commonpath`` raises); never contained.
        return False


def validate_destination(raw: Any, workspace: Path | str | None = None) -> Path:
    """Validate a typed transfer destination (outside the workspace).

    Returns the absolute ``Path`` (not resolved against the workspace).
    Raises ``ValueError`` shaped ``dest: bad-destination: ...`` when the
    destination is relative, contains ``..``, NUL/newline, shell
    metachars, sits on no real drive, or (when ``workspace`` is given)
    IS the workspace or sits inside it. Callers that copy a workspace
    bundle pass their workspace so a destination can never overlap the
    source tree; the source side also stays confined via ``safe_join``.
    """
    text = raw if isinstance(raw, str) else str(raw) if raw is not None else ""
    if not isinstance(raw, str) or not text.strip():
        raise ValueError("dest: bad-destination: destination must be a non-empty path")
    if "\x00" in text:
        raise ValueError("dest: bad-destination: destination contains NUL")
    if "\n" in text or "\r" in text:
        raise ValueError("dest: bad-destination: destination contains a newline")
    stripped = text.strip()
    # Shell metachars (defense in depth; we never shell out).
    for char in _SHELL_CHARS:
        if char in stripped:
            raise ValueError(
                f"dest: bad-destination: destination contains {char!r} (shell metachar)"
            )
    if "$(" in stripped:
        raise ValueError("dest: bad-destination: destination contains '$(' (shell metachar)")
    candidate = Path(stripped)
    if not candidate.is_absolute():
        raise ValueError(
            f"{stripped}: bad-destination: destination must be absolute (got relative)"
        )
    if ".." in candidate.parts:
        raise ValueError(f"{stripped}: bad-destination: destination must not contain '..'")
    # Real drive: the anchor (``C:\\`` or ``/``) must exist. The full path
    # itself is created on demand, so only the anchor is checked.
    try:
        anchor = Path(candidate.anchor) if candidate.anchor else None
    except Exception:
        anchor = None
    if anchor is not None and str(anchor):
        try:
            if not Path(str(anchor)).exists():
                raise ValueError(f"{stripped}: bad-destination: drive does not exist ({anchor})")
        except ValueError:
            raise
        except Exception as exc:
            raise ValueError(f"{stripped}: bad-destination: cannot check drive: {exc}") from exc
    if workspace is not None and _is_within(candidate, Path(workspace)):
        raise ValueError(
            f"{stripped}: bad-destination: destination is inside the workspace "
            "(choose a location outside it)"
        )
    return candidate


def _iter_source_files(src: Path) -> list[Path]:
    """All files under ``src`` (sorted, relative-walk, no dirs)."""
    out: list[Path] = []
    for path in sorted(src.iterdir()):
        if _linked(path):
            raise ValueError(f"{path}: path-traversal: linked bundle entry")
        if path.is_dir():
            out.extend(_iter_source_files(path))
        elif path.is_file():
            out.append(path)
        else:
            raise ValueError(f"{path}: bad-bundle: expected a regular file")
    return out


def _sha256_of(path: Path) -> tuple[int, str]:
    """``(size, hex-sha256)`` of one file (streamed)."""
    digest = hashlib.sha256()
    size = 0
    with open(path, "rb") as handle:
        while True:
            chunk = handle.read(_COPY_CHUNK)
            if not chunk:
                break
            size += len(chunk)
            digest.update(chunk)
    return size, digest.hexdigest()


def copy_bundle_with_hashes(
    src: Path,
    dst: Path,
    progress_cb: Callable[[int, int], None] | None = None,
    *,
    cancel_cb: Callable[[], bool] | None = None,
) -> dict[str, dict[str, Any]]:
    """Copy ``src`` dir to ``dst`` (fresh dir), hashing during copy.

    Returns ``{rel-posix: {size, sha256}}`` for the SOURCE files. Calls
    ``progress_cb(copied, total)`` after each chunk; aborts with
    ``InterruptedError`` when ``cancel_cb`` returns True. Raises
    ``FileExistsError`` when ``dst`` exists (callers check ``force`` first)
    and ``OSError`` on IO failure. Never deletes anything.
    """
    src = Path(src)
    dst = Path(dst)
    if dst.exists():
        raise FileExistsError(f"{dst}: exists: destination bundle dir already exists")
    files = _iter_source_files(src)
    total = 0
    for path in files:
        try:
            total += path.stat().st_size
        except OSError:
            pass
    copied = 0
    if progress_cb is not None:
        progress_cb(0, total)
    hashes: dict[str, dict[str, Any]] = {}
    for path in files:
        rel = path.relative_to(src).as_posix()
        target = dst / path.relative_to(src)
        target.parent.mkdir(parents=True, exist_ok=True)
        digest = hashlib.sha256()
        size = 0
        with open(path, "rb") as handle_in, open(target, "wb") as handle_out:
            while True:
                if cancel_cb is not None and cancel_cb():
                    raise InterruptedError(f"{dst}: cancelled: transfer cancelled")
                chunk = handle_in.read(_COPY_CHUNK)
                if not chunk:
                    break
                handle_out.write(chunk)
                digest.update(chunk)
                size += len(chunk)
                copied += len(chunk)
                if progress_cb is not None:
                    progress_cb(copied, total)
        hashes[rel] = {"size": size, "sha256": digest.hexdigest()}
    return hashes


def verify_transfer(src: Path, dst: Path) -> tuple[bool, list[dict[str, str]]]:
    """Verify ``dst`` matches ``src`` (size + sha256 per file).

    Returns ``(ok, errors)`` with errors shaped ``{file, rule, message}``
    (rule ``verify-failed``). A truncated file changes both size and hash,
    so it always fails. Missing files, extra read errors and hash
    mismatches all fail. Never raises on IO problems (they become errors).
    """
    src = Path(src)
    dst = Path(dst)
    errors: list[dict[str, str]] = []
    try:
        sources = _iter_source_files(src)
    except OSError as exc:
        return False, [
            {"file": "bundle", "rule": "verify-failed", "message": f"cannot list source: {exc}"}
        ]
    for path in sources:
        rel = path.relative_to(src).as_posix()
        counterpart = dst / path.relative_to(src)
        if not counterpart.is_file():
            errors.append(
                {
                    "file": rel,
                    "rule": "verify-failed",
                    "message": f"{rel}: verify-failed: file missing in destination",
                }
            )
            continue
        try:
            src_size, src_hash = _sha256_of(path)
        except OSError as exc:
            errors.append(
                {
                    "file": rel,
                    "rule": "verify-failed",
                    "message": f"{rel}: verify-failed: cannot read source: {exc}",
                }
            )
            continue
        try:
            dst_size, dst_hash = _sha256_of(counterpart)
        except OSError as exc:
            errors.append(
                {
                    "file": rel,
                    "rule": "verify-failed",
                    "message": f"{rel}: verify-failed: cannot read destination: {exc}",
                }
            )
            continue
        if dst_size != src_size:
            errors.append(
                {
                    "file": rel,
                    "rule": "verify-failed",
                    "message": (
                        f"{rel}: verify-failed: size mismatch: expected {src_size}, got {dst_size}"
                    ),
                }
            )
            continue
        if dst_hash.lower() != src_hash.lower():
            errors.append(
                {
                    "file": rel,
                    "rule": "verify-failed",
                    "message": f"{rel}: verify-failed: sha256 mismatch (truncated or corrupt?)",
                }
            )
    if errors:
        return False, errors
    if not sources:
        return False, [
            {
                "file": "bundle",
                "rule": "verify-failed",
                "message": "bundle: verify-failed: no files to verify",
            }
        ]
    return True, []


def export_metadata(bundle: Path) -> dict[str, Any]:
    from bundle.verdict import snapshot

    state = snapshot(bundle)
    if state is None:
        return {"revision": None, "size_bytes": None}
    return {
        "revision": hashlib.sha256(json.dumps(state, sort_keys=True).encode()).hexdigest(),
        "size_bytes": sum(info[0] for info in state["files"].values()),
    }



def _linked(path: Path) -> bool:
    try:
        info = path.lstat()
    except FileNotFoundError:
        return False
    return stat.S_ISLNK(info.st_mode) or bool(
        getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT
    )


def checked_target(workspace: Path, src: Path, destination: str, stored: Path | None = None) -> Path:
    target = validate_destination(destination, workspace) / src.name
    if stored is not None and stored != target:
        raise ValueError(f"{stored}: bad-destination: expected {target}")
    if _linked(target) or _is_within(target, workspace) or _is_within(workspace, target):
        raise ValueError(f"{target}: bad-destination: linked or overlapping destination")
    return target


def transfer_bundle(
    workspace: Path, bundle: str, destination: str, *, force: bool = False,
    stored: Path | None = None, progress_cb=None, cancel_cb=None, book_id: str | None = None,
) -> tuple[Path, str | None, list[dict[str, str]]]:
    src = safe_join(workspace, bundle)
    if src == workspace.resolve() or not (src / "manifest.json").is_file():
        raise ValueError(f"{bundle}: bad-bundle: missing manifest")
    target = checked_target(workspace, src, destination, stored)
    backup = target.with_name(target.name + ".auloud-bak")
    if _linked(backup) or _is_within(workspace, backup):
        raise ValueError(f"{backup}: bad-destination: unsafe backup")
    if not target.exists() and backup.exists():
        backup.replace(target)
    if target.exists() and (not force or not target.is_dir()):
        raise FileExistsError(f"{target}: exists: refusing to overwrite")
    _iter_source_files(src)
    if book_id is not None:
        from draft import book_id_for_sha256

        manifest = json.loads((src / "manifest.json").read_text(encoding="utf-8"))
        sha = (manifest.get("source") or {}).get("sha256")
        if manifest.get("id") != book_id and not (sha and book_id_for_sha256(sha) == book_id):
            raise ValueError(f"{bundle}: bad-bundle: export belongs to another book")
    revision = export_metadata(src)["revision"]
    target.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=target.parent, prefix=f".tmp-{src.name}-") as tmp:
        staging = Path(tmp) / src.name
        copy_bundle_with_hashes(src, staging, progress_cb=progress_cb, cancel_cb=cancel_cb)
        ok, errors = verify_transfer(src, staging)
        if cancel_cb and cancel_cb():
            raise InterruptedError("Transfer cancelled")
        if not ok:
            return target, revision, errors
        checked_target(workspace, src, destination, target)
        replacing = target.exists()
        if replacing:
            if not force or backup.exists():
                raise FileExistsError(f"{target}: exists: check destination and backup")
            target.replace(backup)
        try:
            staging.replace(target)
        except OSError:
            if replacing and not target.exists():
                backup.replace(target)
            raise
        if replacing:
            shutil.rmtree(backup, ignore_errors=True)
    return target, revision, []
