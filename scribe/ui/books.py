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

"""Slice 6 UI3: Books scan and Book detail assembly (status derivation only).

Workspace layout (UI3 decision, documented for UI4+):

- ``<workspace>/*.epub|*.pdf`` — source files (recursive scan, skipping
  dot-dirs plus ``.scribe/``, ``bundles/``, ``jobs/``, ``models/``,
  ``logs/`` and the bundle-internal ``source/`` copies, so a bundle's
  ``source/book.epub`` never becomes a second book).
- ``<workspace>/.scribe/<book-id>/`` — draft work folder (``script.json``,
  ``cast.yaml``, ``draft_report.md``, ``cast_report.md``, plus the UI1
  ``.scribe.lock`` and the UI3 ``events.jsonl`` seam described below).
- ``<workspace>/bundles/<bundle-id>/`` — rendered bundles (``manifest.json``).

Book id is the existing draft scheme (``draft.book_id_for_file``: UUIDv5
over the source sha256), so the UI, the CLI and the Player agree. Range
bundles carry a range-aware id (D7); they map back to the book via
``manifest.source.sha256`` when present, else by exact id match.

Status chips (all derived from files; this module never triggers work):

- Drafted: ``script.json`` parses with at least one chapter.
- Cast edited: ``cast.yaml`` mtime newer than ``script.json`` mtime (1 s
  tolerance; a fresh draft writes both together, a hand/UI edit touches
  only the cast — heuristic, documented).
- Rendering: the per-book ``.scribe.lock`` names a live holder (see
  :mod:`lock`; stale locks are ignored). Percent comes from the
  ``events.jsonl`` tail when present (cached+rendered over the script
  sentence total, clamped 0-100); otherwise the chip is bare.
- Valid: any mapped bundle passes :func:`bundle.validate.validate_bundle`.
- On tablet (UI8): the ``.scribe-transfers.json`` record with a matching
  bundle manifest id and ``verified`` true (a rebuild with a new id clears
  the chip; no match means False).

Draft-as-job seam (UI4 owns the machinery): the upload route saves the file
and creates a draft job; progress persists as ``events.jsonl`` in the work
dir using the UI1 key contract
``{event, chapter, sid, cached, rendered, audio_ms, wall_s}`` with
draft-specific event names (``draft_start``/``draft_done``/``draft_failed``).
No cast editing, no transfer record here.
"""

from __future__ import annotations

import json
import os
import re
import stat
from functools import lru_cache
from pathlib import Path
from typing import Any

#: Work-folder root name inside the workspace (mirrors the CLI default).
WORK_DIRNAME = ".scribe"
#: Bundle root name inside the workspace (mirrors the build default).
BUNDLES_DIRNAME = "bundles"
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
#: Draft seam file inside each work dir (UI1 key contract, draft event names).
EVENTS_FILENAME = "events.jsonl"
#: Filenames inside each work dir (mirror draft.py constants by name).
SCRIPT_FILENAME = "script.json"
CAST_FILENAME = "cast.yaml"
CAST_REPORT_FILENAME = "cast_report.md"
#: mtime slack so a fresh draft (two writes in one second) is not "edited".
CAST_EDIT_TOLERANCE_S = 1.0
#: Book-id path guard (UUIDs pass; traversal/absolute/drive shapes never do).
_ID_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]*")


def work_root(workspace: Path | str) -> Path:
    """``<workspace>/.scribe`` (created on demand by callers that write)."""
    return Path(workspace) / WORK_DIRNAME


def bundles_root(workspace: Path | str) -> Path:
    """``<workspace>/bundles`` (may be absent; scan treats it as empty)."""
    return Path(workspace) / BUNDLES_DIRNAME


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
    if _ID_RE.fullmatch(text) is None:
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
            if path.suffix.lower() in SOURCE_SUFFIXES and path.is_file():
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


@lru_cache(maxsize=4096)
def _source_metadata(path: Path, sha256: str) -> tuple[str, str | None]:
    from draft import read_book_metadata

    return read_book_metadata(path)


def _read_json_file(path: Path) -> dict[str, Any] | None:
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError, RecursionError):
        return None
    return data if isinstance(data, dict) else None


def _script_chapters(script: dict[str, Any]) -> list[dict[str, Any]]:
    chapters = script.get("chapters")
    return chapters if isinstance(chapters, list) else []


def _script_sentence_total(script: dict[str, Any]) -> int:
    total = 0
    for chapter in _script_chapters(script):
        if not isinstance(chapter, dict):
            continue
        for block in chapter.get("blocks") or []:
            if not isinstance(block, dict):
                continue
            sentences = block.get("sentences") or []
            if isinstance(sentences, list):
                total += len(sentences)
    return total


def _draft_summary(work_dir: Path) -> dict[str, Any] | None:
    from draft import book_id_for_sha256
    from text.attribution import ATTRIBUTION_RULES_VERSION

    path = work_dir / SCRIPT_FILENAME
    try:
        stat = path.stat()
    except OSError:
        return None
    meta = _read_json_file(work_dir / "draft_meta.json")
    if (
        meta
        and meta.get("book_id") == work_dir.name
        and meta.get("script_size") == stat.st_size
        and meta.get("script_mtime_ns") == stat.st_mtime_ns
        and meta.get("attribution_rules_version") == ATTRIBUTION_RULES_VERSION
        and isinstance(meta.get("title"), str)
        and isinstance(meta.get("author"), (str, type(None)))
        and isinstance(meta.get("source_sha256"), str)
        and re.fullmatch("[0-9a-f]{64}", meta["source_sha256"])
        and book_id_for_sha256(meta["source_sha256"]) == work_dir.name
        and all(
            type(meta.get(k)) is int and meta[k] >= 0 for k in ("chapter_count", "total_sentences")
        )
    ):
        return meta
    script = _read_json_file(path)
    if script is None:
        return None
    return {
        "title": script.get("title"),
        "author": script.get("author"),
        "source_file": script.get("source_file"),
        "chapter_count": len(_script_chapters(script)),
        "total_sentences": _script_sentence_total(script),
    }


def has_cast_edits(work_dir: Path) -> bool:
    """True when ``cast.yaml`` is newer than ``script.json`` (edit heuristic).

    A fresh draft writes both within the same second; only a later touch
    (hand edit or a future UI6 patch) flips the chip. Missing files mean
    False (nothing to compare).
    """
    script = work_dir / SCRIPT_FILENAME
    cast = work_dir / CAST_FILENAME
    if not (script.is_file() and cast.is_file()):
        return False
    try:
        return (
            cast.stat().st_mtime > script.stat().st_mtime + CAST_EDIT_TOLERANCE_S
        )
    except OSError:
        return False


def is_rendering(work_dir: Path) -> bool:
    """True when the per-book lock names a live holder (stale locks ignored).

    Uses :mod:`lock` liveness (Windows OpenProcess / POSIX kill) plus the
    24 h age cap, mirroring :func:`lock.acquire_work_lock` without taking it.
    """
    try:
        from lock import LOCK_FILENAME, STALE_AFTER_S, _pid_alive, _read_lock
    except ImportError:
        return False
    path = work_dir / LOCK_FILENAME
    if not path.is_file():
        return False
    data = _read_lock(path)
    if data is None:
        return False
    holder = data.get("pid")
    if isinstance(holder, int):
        try:
            if holder == os.getpid():
                return True
        except Exception:
            pass
    from datetime import datetime, timezone

    age_s: float | None = None
    try:
        stamp = datetime.fromisoformat(str(data.get("started_at") or "").replace("Z", "+00:00"))
        age_s = (datetime.now(timezone.utc) - stamp).total_seconds()
    except (ValueError, TypeError):
        age_s = None
    alive = _pid_alive(holder) if isinstance(holder, int) else False
    if not alive:
        return False
    if age_s is not None and age_s > STALE_AFTER_S:
        return False
    return True


def read_events_tail(work_dir: Path) -> dict[str, Any] | None:
    """Last JSON object of the work-dir ``events.jsonl`` seam, or None."""
    limit = 256 * 1024
    try:
        with (work_dir / EVENTS_FILENAME).open("rb") as stream:
            start = max(0, stream.seek(0, os.SEEK_END) - limit)
            stream.seek(start)
            lines = stream.read(limit).split(b"\n")
    except OSError:
        return None
    if start:
        lines.pop(0)  # Partial line at the start of the window.
    for line in reversed(lines):
        if len(line) > 64 * 1024:
            continue
        try:
            data = json.loads(line)
        except (ValueError, RecursionError):
            continue
        if isinstance(data, dict):
            return data
    return None


def rendering_percent(script_total: int, tail: dict[str, Any] | None) -> int | None:
    """0-100 progress from an events tail, or None when unknowable.

    ``cached + rendered`` over the script sentence total (build events are
    cumulative per the UI1 contract). A ``draft_done``/``build_done`` tail
    means the run finished, so no percent is reported (not rendering). A
    Rust-engine ``synth_progress`` tail reports ``done/total`` of its own batch.
    """
    if not tail:
        return None
    if tail.get("event") == "synth_progress":
        try:
            done, total = int(tail.get("done") or 0), int(tail.get("total") or 0)
        except (TypeError, ValueError):
            return None
        return max(0, min(100, round(100.0 * done / total))) if total > 0 else None
    if not script_total or script_total <= 0:
        return None
    if tail.get("event") in ("draft_done", "build_done"):
        return None
    try:
        done = int(tail.get("cached") or 0) + int(tail.get("rendered") or 0)
    except (TypeError, ValueError):
        return None
    pct = round(100.0 * done / script_total)
    return max(0, min(100, pct))


def parse_validation_errors(errors: list[str]) -> list[dict[str, str]]:
    """Split validator strings into ``{file, rule, message}`` dicts.

    Validator errors already name the file (``text/ch002.json: ...``); the
    rule is the generic ``validation`` (the validator reports messages, not
    rule ids — the file plus message is the actionable part).
    """
    parsed: list[dict[str, str]] = []
    for error in errors:
        text = str(error)
        if ": " in text:
            file_part, _, message = text.partition(": ")
            parsed.append(
                {
                    "file": file_part.strip() or "bundle",
                    "rule": "validation",
                    "message": message.strip(),
                }
            )
        else:
            parsed.append({"file": "bundle", "rule": "validation", "message": text})
    return parsed


def validate_bundle_safe(
    bundle_dir: Path, *, probe: Any | None = None
) -> tuple[bool, list[dict[str, str]]]:
    """Explicit checks always run in full, even with a matching verdict."""
    try:
        from bundle.verdict import validate_and_record

        result = validate_and_record(bundle_dir, probe=probe)
    except Exception as exc:
        return False, [
            {"file": "bundle", "rule": "validation", "message": f"validation crashed: {exc}"}
        ]
    return result.ok, parse_validation_errors(result.errors)


def _bundle_status(bundle: Path, *, validate=False, probe=None) -> tuple[str, list[dict[str, str]]]:
    if validate:
        ok, errors = validate_bundle_safe(bundle, probe=probe)
    else:
        from bundle.verdict import last_validation

        result = last_validation(bundle)
        if result is None:
            return "needs_revalidation", []
        ok, errors = result.ok, parse_validation_errors(result.errors)
    return ("verified" if ok else "invalid"), errors


def _book_status(statuses: list[str]) -> str:
    if "needs_revalidation" in statuses:
        return "needs_revalidation"
    if "verified" in statuses:
        return "verified"
    return "invalid" if statuses else "none"


def _read_cast_summary(work_dir: Path) -> dict[str, Any]:
    """Counts for the detail stepper from ``cast.yaml`` (never raises)."""
    path = work_dir / CAST_FILENAME
    empty: dict[str, Any] = {
        "characters": 0,
        "aliases": 0,
        "overrides": 0,
        "character_names": [],
        "has_narrator": False,
    }
    if not path.is_file():
        return empty
    try:
        from text.cast import read_cast
    except ImportError:
        return empty
    try:
        cast = read_cast(path)
    except (OSError, ValueError):
        return empty
    if not isinstance(cast, dict):
        return empty
    characters = cast.get("characters")
    aliases = cast.get("aliases")
    overrides = cast.get("overrides")
    names: list[str] = []
    if isinstance(characters, dict):
        names = sorted(str(k) for k in characters if isinstance(k, str))
    alias_count = 0
    if isinstance(aliases, dict):
        for surfaces in aliases.values():
            if isinstance(surfaces, list):
                alias_count += sum(1 for s in surfaces if isinstance(s, str))
    override_count = len(overrides) if isinstance(overrides, list) else 0
    return {
        "characters": len(names),
        "aliases": alias_count,
        "overrides": override_count,
        "character_names": names,
        "has_narrator": isinstance(cast.get("narrator"), dict),
    }


def _chapter_summaries(script: dict[str, Any]) -> tuple[list[dict[str, Any]], int, float]:
    """``(chapters, total_sentences, total_chars)`` for the detail stepper.

    Per-chapter estimate reuses the draft heuristic (chars/15); durations
    are estimates until a bundle exists (bundle chapters carry real timings
    in the ``bundles`` section below).
    """
    try:
        from draft import estimate_seconds
    except ImportError:

        def estimate_seconds(chars: int) -> float:  # type: ignore[no-redef]
            return chars / 15.0

    chapters: list[dict[str, Any]] = []
    total_sentences = 0
    total_chars = 0
    for raw in _script_chapters(script):
        if not isinstance(raw, dict):
            continue
        sentences = 0
        chars = 0
        for block in raw.get("blocks") or []:
            if not isinstance(block, dict):
                continue
            for sentence in block.get("sentences") or []:
                if not isinstance(sentence, dict):
                    continue
                sentences += 1
                text = sentence.get("text")
                chars += len(str(text).strip()) if isinstance(text, str) else 0
        total_sentences += sentences
        total_chars += chars
        index = raw.get("chapter")
        chapters.append(
            {
                "index": index if isinstance(index, int) else 0,
                "title": str(raw.get("title") or ""),
                "sentences": sentences,
                "est_seconds": round(estimate_seconds(chars), 1),
            }
        )
    chapters.sort(key=lambda c: c["index"])
    return chapters, total_sentences, total_chars


def scan_books(
    workspace: Path | str,
    *,
    draft_jobs: dict[str, dict[str, Any]] | None = None,
    probe: Any | None = None,
) -> list[dict[str, Any]]:
    """List every book visible from ``workspace`` files (read-only, sorted).

    Merges source files, work folders and bundles by book id (see the
    module docstring for the range-bundle mapping). ``draft_jobs`` is the
    app's in-memory draft states (``{book_id: {status, error}}``); ``probe``
    is the validator seam. Never triggers work (no draft/build calls).
    """
    root = Path(workspace).resolve()
    work = root / WORK_DIRNAME
    bundles = root / BUNDLES_DIRNAME
    jobs = draft_jobs or {}

    try:
        from draft import book_id_for_sha256
    except ImportError:
        book_id_for_sha256 = None  # type: ignore[assignment]

    books: dict[str, dict[str, Any]] = {}
    statuses: dict[str, list[str]] = {}
    bundle_ids: dict[str, list[str]] = {}
    try:
        from .transfer import is_on_tablet as _is_on_tablet
        from .transfer import read_transfers as _read_transfers

        transfer_records = _read_transfers(root)
        if not isinstance(transfer_records, dict):
            transfer_records = {}
    except Exception:
        transfer_records = {}
        _is_on_tablet = None  # type: ignore[assignment]

    def _ensure(book_id: str) -> dict[str, Any]:
        entry = books.get(book_id)
        if entry is None:
            entry = {
                "id": book_id,
                "title": book_id,
                "author": None,
                "source_file": None,
                "source_type": None,
                "chapters": 0,
                "sentences": 0,
                "drafted": False,
                "cast_edited": False,
                "rendering": False,
                "rendering_percent": None,
                "draft_status": "none",
                "valid": False,
                "bundles": 0,
                # UI8: transfer record owns this (None until a verified
                # transfer with a matching bundle id).
                "on_tablet": False,
                "transfer": None,
            }
            books[book_id] = entry
        return entry

    # Sources first (titles from metadata when readable, else the stem).
    for source in find_source_files(root):
        pair = _book_id_for_source(source)
        if pair is None:
            continue
        book_id, _sha = pair
        entry = _ensure(book_id)
        try:
            rel = source.relative_to(root).as_posix()
        except ValueError:
            continue
        entry["source_file"] = rel
        entry["source_type"] = source.suffix.lower().lstrip(".")
        try:
            title, author = _source_metadata(source, _sha)
        except Exception:
            title, author = source.stem, None
        entry["title"] = title or source.stem
        entry["author"] = author

    # Work folders (draft state).
    if work.is_dir():
        for child in sorted(work.iterdir()):
            if not child.is_dir() or child.name.startswith("."):
                continue
            if child.name == "jobs":
                continue  # UI4 job store (absent in UI3); never a book.
            book_id = child.name
            if _ID_RE.fullmatch(book_id) is None:
                continue
            summary = _draft_summary(child)
            entry = _ensure(book_id)
            if summary is not None:
                entry["drafted"] = summary["chapter_count"] > 0
                entry["chapters"] = summary["chapter_count"]
                entry["sentences"] = summary["total_sentences"]
                title = summary.get("title")
                if isinstance(title, str) and title.strip():
                    entry["title"] = title
                author = summary.get("author")
                entry["author"] = author if isinstance(author, str) else None
                if entry["source_file"] is None:
                    source_name = summary.get("source_file")
                    if isinstance(source_name, str) and source_name:
                        entry["source_file"] = source_name
            entry["cast_edited"] = has_cast_edits(child)
            rendering = is_rendering(child)
            entry["rendering"] = rendering
            tail = read_events_tail(child)
            if rendering:
                entry["rendering_percent"] = rendering_percent(entry["sentences"], tail)
            else:
                entry["rendering_percent"] = None
            job = jobs.get(book_id)
            if isinstance(job, dict) and isinstance(job.get("status"), str):
                entry["draft_status"] = job["status"]
            elif tail is not None and tail.get("event") == "draft_failed":
                entry["draft_status"] = "failed"
            elif entry["drafted"]:
                entry["draft_status"] = "done"
            elif tail is not None and tail.get("event") == "draft_start":
                entry["draft_status"] = "drafting"

    # Bundles (validity + mapping back to books).
    if bundles.is_dir():
        for child in sorted(bundles.iterdir()):
            if child.suffix in {".tmp", ".bak"} or not child.is_dir():
                continue
            manifest = _read_json_file(child / "manifest.json")
            if manifest is None:
                continue
            manifest_id = manifest.get("id")
            if not isinstance(manifest_id, str) or not manifest_id:
                continue
            target: str | None = None
            if manifest_id in books:
                target = manifest_id
            else:
                source = manifest.get("source")
                sha = source.get("sha256") if isinstance(source, dict) else None
                if (
                    isinstance(sha, str)
                    and len(sha) == 64
                    and book_id_for_sha256 is not None
                ):
                    try:
                        candidate = book_id_for_sha256(sha)
                    except Exception:
                        candidate = None
                    if candidate is not None and candidate in books:
                        target = candidate
            if target is None:
                # Orphan bundle (source removed): still listed so its Valid
                # chip is visible; detail shows bundle info without draft.
                target = manifest_id
                entry = _ensure(target)
                title = manifest.get("title")
                entry["title"] = str(title) if isinstance(title, str) else target
                author = manifest.get("author")
                entry["author"] = author if isinstance(author, str) else None
            entry = books[target]
            status, _ = _bundle_status(child)
            statuses.setdefault(target, []).append(status)
            entry["bundles"] = int(entry["bundles"]) + 1
            if status == "verified":
                entry["valid"] = True
            bundle_ids.setdefault(target, [])
            if manifest_id not in bundle_ids[target]:
                bundle_ids[target].append(manifest_id)

    # In-memory draft states for books with no work dir yet (just uploaded).
    for book_id, job in jobs.items():
        if book_id in books or not isinstance(job, dict):
            continue
        if _ID_RE.fullmatch(str(book_id)) is None:
            continue
        entry = _ensure(str(book_id))
        status = job.get("status")
        entry["draft_status"] = status if isinstance(status, str) else "drafting"
        filename = job.get("filename")
        if isinstance(filename, str) and filename:
            entry["source_file"] = filename
            entry["title"] = Path(filename).stem

    # UI8 transfer records: On tablet only with a matching bundle id.
    for book_id, entry in books.items():
        entry["validation_status"] = _book_status(statuses.get(book_id, []))
        record = transfer_records.get(book_id)
        if not isinstance(record, dict):
            entry["on_tablet"] = False
            entry["transfer"] = None
            continue
        entry["transfer"] = dict(record)
        try:
            entry["on_tablet"] = bool(
                _is_on_tablet(record, bundle_ids.get(book_id, []))
                if _is_on_tablet is not None
                else False
            )
        except Exception:
            entry["on_tablet"] = False

    ordered = sorted(books.values(), key=lambda b: str(b["title"]).lower())
    # Drafting books without files sort with the rest; chips stay False.
    return ordered


def get_book_detail(
    workspace: Path | str,
    book_id: str,
    *,
    draft_jobs: dict[str, dict[str, Any]] | None = None,
    probe: Any | None = None,
    validate: bool = False,
) -> dict[str, Any]:
    """Stepper state for one book, from work-dir files only (never works).

    Raises ``ValueError`` (``path-traversal``) for bad ids and ``KeyError``
    (``book-not-found``) when no source, work folder or bundle matches.
    """
    check_book_id(book_id)
    root = Path(workspace).resolve()
    work = root / WORK_DIRNAME
    bundles = root / BUNDLES_DIRNAME
    jobs = draft_jobs or {}

    try:
        from draft import book_id_for_sha256
    except ImportError:
        book_id_for_sha256 = None  # type: ignore[assignment]

    work_dir = work / book_id
    work_exists = work_dir.is_dir()

    # Known book? work folder, memory job, mapped bundle, or source match.
    # (No file contents read here: the script is read after the slow scan
    # below, so one request never mixes a pre-draft script read with a
    # post-draft job status. The draft thread sets in-memory done only
    # after run_draft returns, so done always implies the files exist.)
    known = (
        work_exists
        or book_id in jobs
        or any(
            (_book_id_for_source(p) or (None,))[0] == book_id
            for p in find_source_files(root)
        )
    )
    mapped_bundles: list[dict[str, Any]] = []
    if bundles.is_dir():
        for child in sorted(bundles.iterdir()):
            if child.suffix in {".tmp", ".bak"} or not child.is_dir():
                continue
            manifest = _read_json_file(child / "manifest.json")
            if manifest is None:
                continue
            manifest_id = manifest.get("id")
            match = manifest_id == book_id
            if not match and book_id_for_sha256 is not None:
                source = manifest.get("source")
                sha = source.get("sha256") if isinstance(source, dict) else None
                if isinstance(sha, str) and len(sha) == 64:
                    try:
                        match = book_id_for_sha256(sha) == book_id
                    except Exception:
                        match = False
            if not match:
                continue
            known = True
            status, errors = _bundle_status(child, validate=validate, probe=probe)
            chapters_raw = manifest.get("chapters")
            chapter_count = len(chapters_raw) if isinstance(chapters_raw, list) else 0
            total_ms = 0
            if isinstance(chapters_raw, list):
                for item in chapters_raw:
                    if isinstance(item, dict) and isinstance(item.get("duration_ms"), int):
                        total_ms += int(item["duration_ms"])
            try:
                rel = child.relative_to(root).as_posix()
            except ValueError:
                rel = child.name
            mapped_bundles.append(
                {
                    "id": manifest_id,
                    "path": rel,
                    "chapters": chapter_count,
                    "duration_ms": total_ms,
                    "valid": status == "verified",
                    "validation_status": status,
                    "errors": errors,
                }
            )
    if not known:
        raise KeyError(f"{book_id}: book-not-found: no source, work folder or bundle matches")

    # Fresh script read (after the slow scan above) plus a fresh job lookup
    # right after it, so status and files agree. If the job says finished
    # but the first read missed the file (draft landed between the two),
    # one re-read closes it: done implies the files are on disk.
    script = _read_json_file(work_dir / SCRIPT_FILENAME) if work_exists else None
    job = jobs.get(book_id)
    job_status = job.get("status") if isinstance(job, dict) else None
    if job_status in ("done", "failed") and script is None and work_exists:
        script = _read_json_file(work_dir / SCRIPT_FILENAME)

    chapters: list[dict[str, Any]] = []
    total_sentences = 0
    total_chars = 0
    title = book_id
    author: str | None = None
    source_file: str | None = None
    source_sha: str | None = None
    if script is not None:
        chapters, total_sentences, total_chars = _chapter_summaries(script)
        raw_title = script.get("title")
        if isinstance(raw_title, str) and raw_title.strip():
            title = raw_title
        raw_author = script.get("author")
        author = raw_author if isinstance(raw_author, str) else None
        raw_source = script.get("source_file")
        source_file = raw_source if isinstance(raw_source, str) else None
        raw_sha = script.get("source_sha256")
        source_sha = raw_sha if isinstance(raw_sha, str) else None
    else:
        for source in find_source_files(root):
            pair = _book_id_for_source(source)
            if pair is not None and pair[0] == book_id:
                try:
                    source_file = source.relative_to(root).as_posix()
                except ValueError:
                    source_file = source.name
                title = source.stem
                try:
                    meta_title, meta_author = _source_metadata(source, pair[1])
                    title = meta_title or title
                    author = meta_author
                except Exception:
                    author = None
                source_sha = pair[1]
                break

    cast = (
        _read_cast_summary(work_dir)
        if work_dir.is_dir()
        else _read_cast_summary(root / "__none__")
    )
    rendering = is_rendering(work_dir) if work_dir.is_dir() else False
    tail = read_events_tail(work_dir) if work_dir.is_dir() else None
    percent = rendering_percent(total_sentences, tail) if rendering else None
    # Fresh job lookup beside the tail read (both post-date the slow scan,
    # so a draft that lands mid-request shows consistently).
    job = jobs.get(book_id)
    job_status = job.get("status") if isinstance(job, dict) else None
    if isinstance(job_status, str):
        draft_status = job_status
        draft_error = job.get("error") if isinstance(job, dict) else None
    elif tail is not None and tail.get("event") == "draft_failed":
        draft_status = "failed"
        draft_error = tail.get("error")
    elif script is not None and _script_chapters(script):
        draft_status = "done"
        draft_error = None
    elif tail is not None and tail.get("event") == "draft_start":
        draft_status = "drafting"
        draft_error = None
    else:
        draft_status = "none"
        draft_error = None

    # Final consistency: a finished job implies the files are on disk (the
    # draft thread updates memory only after run_draft returns), but the
    # script above may pre-date a draft that landed during this request's
    # slow scans. One re-read closes the tear for good.
    if draft_status in ("done", "failed") and not chapters and work_dir.is_dir():
        fresh = _read_json_file(work_dir / SCRIPT_FILENAME)
        if fresh is not None and _script_chapters(fresh):
            script = fresh
            chapters, total_sentences, total_chars = _chapter_summaries(script)
            raw_title = script.get("title")
            if isinstance(raw_title, str) and raw_title.strip():
                title = raw_title
            raw_author = script.get("author")
            author = raw_author if isinstance(raw_author, str) else None
            raw_source = script.get("source_file")
            source_file = raw_source if isinstance(raw_source, str) else None
            raw_sha = script.get("source_sha256")
            source_sha = raw_sha if isinstance(raw_sha, str) else None

    from audio.review import findings

    validation_errors: list[dict[str, str]] = []
    for bundle in mapped_bundles:
        validation_errors.extend(bundle["errors"])
    valid = any(b["valid"] for b in mapped_bundles)

    # UI8 transfer record: On tablet only when the recorded bundle id still
    # matches one of the mapped bundles (a rebuild clears the chip).
    try:
        from .transfer import get_transfer_record as _get_record
        from .transfer import is_on_tablet as _is_on_tablet_detail

        record = _get_record(root, book_id)
    except Exception:
        record = None
        _is_on_tablet_detail = None  # type: ignore[assignment]
    mapped_ids = [
        str(b.get("id"))
        for b in mapped_bundles
        if isinstance(b.get("id"), str) and b.get("id")
    ]
    try:
        on_tablet = bool(
            _is_on_tablet_detail(record, mapped_ids)
            if _is_on_tablet_detail is not None
            else False
        )
    except Exception:
        on_tablet = False

    return {
        "id": book_id,
        "title": title,
        "author": author,
        "source_file": source_file,
        "source_sha256": source_sha,
        "drafted": script is not None and len(_script_chapters(script)) > 0,
        "draft_status": draft_status,
        "draft_error": draft_error,
        "cast_edited": has_cast_edits(work_dir) if work_dir.is_dir() else False,
        "rendering": rendering,
        "rendering_percent": percent,
        "chapters": chapters,
        "total_sentences": total_sentences,
        "cast": cast,
        "bundles": mapped_bundles,
        "speech_review": findings(work_dir),
        "bundles_dir": str(bundles),
        "valid": valid,
        "validation_status": _book_status([b["validation_status"] for b in mapped_bundles]),
        "validation": validation_errors,
        "on_tablet": on_tablet,
        "transfer": dict(record) if isinstance(record, dict) else None,
    }


def delete_book(
    workspace: Path | str,
    book_id: str,
    *,
    draft_jobs_mem: dict[str, Any] | None = None,
    manager: Any | None = None,
) -> dict[str, Any]:
    """Remove every trace of a book: sources, work dir, bundles, jobs.

    Cancels live jobs first (best effort), then deletes all source files
    mapping to ``book_id`` (real paths, nested folders included), the
    ``.scribe/<book-id>`` work dir, bundle dirs whose manifest id matches
    or whose ``source.sha256`` maps back, the book's job-store dirs, its
    transfer record, and its in-memory draft entry.

    Returns ``{"book_id", "removed"}`` (workspace-relative paths plus
    ``job:<id>`` markers). Raises ``ValueError`` (``path-traversal``) for
    bad ids and ``KeyError`` (``book-not-found``) when nothing matched:
    an empty delete never reports success.
    """
    import shutil

    check_book_id(book_id)
    root = Path(workspace).resolve()
    removed: list[str] = []

    def _rel(path: Path) -> str:
        try:
            return path.relative_to(root).as_posix()
        except ValueError:
            return path.name

    def _drop_dir(path: Path) -> bool:
        try:
            if path.is_symlink():
                path.unlink()
            elif path.is_dir():
                shutil.rmtree(path)
            else:
                return False
        except OSError:
            return False
        return not path.exists()

    if manager is not None:
        try:
            for job_id in manager.delete_jobs_for_book(book_id):
                removed.append(f"job:{job_id}")
        except Exception:
            pass

    for source in find_source_files(root):
        # Never use the display cache to authorize a deletion.
        from draft import book_id_for_file

        try:
            pair = book_id_for_file(source)
        except OSError:
            continue
        if pair[0] != book_id:
            continue
        try:
            confined = source.is_relative_to(root)
        except Exception:
            confined = False
        if not confined:
            continue  # symlink target outside the workspace: never touch it
        try:
            source.unlink()
        except OSError:
            continue
        if not source.exists():
            removed.append(_rel(source))

    if _drop_dir(root / WORK_DIRNAME / book_id):
        removed.append(f"{WORK_DIRNAME}/{book_id}")

    try:
        from draft import book_id_for_sha256
    except ImportError:
        book_id_for_sha256 = None  # type: ignore[assignment]
    bundles = root / BUNDLES_DIRNAME
    if bundles.is_dir():
        for child in sorted(bundles.iterdir()):
            if not child.is_dir():
                continue
            manifest = _read_json_file(child / "manifest.json")
            if manifest is None:
                continue
            manifest_id = manifest.get("id")
            match = isinstance(manifest_id, str) and manifest_id == book_id
            if not match and book_id_for_sha256 is not None:
                source = manifest.get("source")
                sha = source.get("sha256") if isinstance(source, dict) else None
                if isinstance(sha, str) and len(sha) == 64:
                    try:
                        match = book_id_for_sha256(sha) == book_id
                    except Exception:
                        match = False
            if match and _drop_dir(child):
                from bundle.verdict import record_path

                removed.append(_rel(child))
                try:
                    record_path(child).unlink(missing_ok=True)
                except OSError:
                    pass

    try:
        from .transfer import delete_transfer_record
    except ImportError:
        delete_transfer_record = None  # type: ignore[assignment]
    if delete_transfer_record is not None:
        try:
            if delete_transfer_record(root, book_id):
                removed.append(".scribe-transfers.json")
        except Exception:
            pass

    had_mem = False
    if draft_jobs_mem is not None:
        try:
            had_mem = draft_jobs_mem.pop(book_id, None) is not None
        except Exception:
            had_mem = False

    if not removed and not had_mem:
        raise KeyError(
            f"{book_id}: book-not-found: no source, work folder, bundle or job matches"
        )
    return {"book_id": book_id, "removed": removed}
