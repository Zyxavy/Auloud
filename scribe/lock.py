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

"""Per-book exclusive lock (Slice 6 UI1): one render/draft per book.

A UI render and a CLI render must never touch the same book at once (plan
risk table). ``acquire_work_lock(work_dir)`` creates ``.scribe.lock`` in
``<work_root>/<book-id>/`` atomically (``O_CREAT | O_EXCL``). The holder
writes JSON with its PID, timestamp, command and unique token. A short OS
lock serializes inspection, replacement and release of that file. The OS
lock is independent of the file being replaced and ends before rendering.

A dead PID or a process that started after the recorded timestamp indicates
a stale lock. A live render can run for any length of time. A new lock with
a missing or incomplete owner is protected while its writer finishes.

Second concurrent runs raise :class:`WorkLockError` naming the file and
the rule (``{file, rule, message}`` shape, no traceback at the CLI).
"""

from __future__ import annotations

import hashlib
import json
import os
import stat
import threading
import time
import uuid
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

#: Lock file name inside ``<work_root>/<book-id>/``.
LOCK_FILENAME = ".scribe.lock"
CAST_COMMAND = "cast edit"
PRUNE_COMMAND = "cache prune"
#: Legacy UI server singleton policy only. Book locks have no age limit.
STALE_AFTER_S = 24 * 3600
#: A lock holder counts as the same process unless it STARTED more than this
#: after the lock timestamp (clock-skew slack; a recycled PID is younger than
#: the lock, so it fails and the lock clears). See :func:`_pid_alive`.
PID_IDENTITY_WINDOW_S = 120.0


class WorkLockError(ValueError):
    """Another run holds this book's work lock (clean, no traceback)."""


@dataclass
class WorkLock:
    """Held lock: release with :meth:`release` (idempotent)."""

    work_dir: Path
    path: Path
    pid: int
    owned: bool = True
    token: str = ""

    def release(self) -> None:
        """Remove the lock file when it is still ours (never others').

        Nested same-PID re-entry (build -> draft) returns ``owned=False``;
        releasing a non-owned handle is a no-op so the outer holder keeps
        exclusivity until its own release.
        """
        if not self.owned or self.pid != os.getpid():
            return
        try:
            with _guard(self.work_dir):
                _regular_lock(self.path)
                data = _read_lock(self.path)
                if data and data.get("pid") == self.pid and data.get("token") == self.token:
                    self.path.unlink()
                self.owned = False
        except (OSError, WorkLockError):
            return

    def __enter__(self) -> WorkLock:
        return self

    def __exit__(self, *exc: Any) -> None:
        self.release()


def _pid_alive(pid: int, *, started_at: str | float | None = None) -> bool:
    """True when a process with ``pid`` plausibly exists (no new deps).

    Windows: ``OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION)`` via
    ``ctypes`` (documented Win32 approach; ``os.kill`` semantics differ on
    Windows). POSIX: ``os.kill(pid, 0)`` (``EPERM`` means alive, ``ESRCH``
    means gone).

    Existence is not identity: PIDs get recycled, and a held handle keeps a
    dead object queryable. When ``started_at`` (lock timestamp, ISO string
    or unix seconds) is given, the holder must not have STARTED AFTER it
    (plus ``PID_IDENTITY_WINDOW_S`` slack for clock skew): a recycled PID is
    always younger than the lock that named the process it replaced, so it
    fails the match, while a holder that had already been running when it
    took the lock is honored however long it had been up. Unknowable start
    times fall back to plain existence (legacy behavior).

    A dead process with an open handle elsewhere still answers existence
    probes with its original start time (passing the identity match), so on
    Windows the exit code is checked too: anything but ``STILL_ACTIVE``
    means gone, however queryable the handle is.
    """
    if not isinstance(pid, int) or isinstance(pid, bool) or pid <= 0:
        return False
    try:
        if os.name == "nt":
            import ctypes.wintypes

            kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
            PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
            STILL_ACTIVE = 259
            handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
            if not handle:
                # ERROR_INVALID_PARAMETER means no such PID. Access denied is unknown.
                return ctypes.get_last_error() != 87
            try:
                code = ctypes.wintypes.DWORD()
                if kernel32.GetExitCodeProcess(handle, ctypes.byref(code)):
                    if code.value != STILL_ACTIVE:
                        return False
            finally:
                kernel32.CloseHandle(handle)
        else:
            os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except (OSError, OverflowError):
        return True
    if started_at is None:
        return True
    try:
        if isinstance(started_at, (int, float)) and not isinstance(started_at, bool):
            stamp = float(started_at)
        else:
            stamp = (
                datetime.fromisoformat(str(started_at).replace("Z", "+00:00"))
                .replace(tzinfo=timezone.utc)
                .timestamp()
            )
    except (ValueError, TypeError, OverflowError):
        return True
    start = _pid_start_time(pid)
    if start is None:
        return True
    return start <= stamp + PID_IDENTITY_WINDOW_S


def _pid_start_time(pid: int) -> float | None:
    """Process start as unix seconds, or None when unknowable (no new deps).

    Windows: ``GetProcessTimes`` creation time via ``ctypes``. POSIX:
    ``/proc/<pid>/stat`` field 22 against ``/proc/stat`` btime. Anything
    unexpected means None (the caller falls back to plain existence).
    """
    if not isinstance(pid, int) or isinstance(pid, bool) or pid <= 0:
        return None
    try:
        if os.name == "nt":
            import ctypes.wintypes

            kernel32 = ctypes.windll.kernel32  # type: ignore[attr-defined]
            handle = kernel32.OpenProcess(0x1000, False, pid)
            if not handle:
                return None
            try:
                creation = ctypes.wintypes.FILETIME()
                discard = ctypes.wintypes.FILETIME()
                if not kernel32.GetProcessTimes(
                    handle,
                    ctypes.byref(creation),
                    ctypes.byref(discard),
                    ctypes.byref(discard),
                    ctypes.byref(discard),
                ):
                    return None
                ticks = (creation.dwHighDateTime << 32) | creation.dwLowDateTime
                return ticks / 10_000_000 - 11_644_473_600.0
            finally:
                kernel32.CloseHandle(handle)
        with open(f"/proc/{pid}/stat", encoding="utf-8") as handle:
            after = handle.read().rsplit(")", 1)[1].split()
        start_ticks = int(after[20])
        ticks_per_sec = os.sysconf(os.sysconf_names["SC_CLK_TCK"])
        with open("/proc/stat", encoding="utf-8") as handle:
            btime = next(int(line.split()[1]) for line in handle if line.startswith("btime"))
        return btime + start_ticks / ticks_per_sec
    except Exception:
        return None


def _read_lock(path: Path) -> dict[str, Any] | None:
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError, RecursionError):
        return None
    return data if isinstance(data, dict) else None


@contextmanager
def _guard(folder: Path) -> Iterator[None]:
    """Serialize book lock transitions across threads and processes."""
    if os.name != "nt":
        import fcntl

        fd = os.open(folder, os.O_RDONLY | os.O_DIRECTORY)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX)
            yield
        finally:
            os.close(fd)
        return

    import ctypes.wintypes

    key = hashlib.sha256(os.fsencode(os.path.normcase(folder.resolve()))).hexdigest()
    kernel = ctypes.WinDLL("kernel32", use_last_error=True)
    kernel.CreateMutexW.restype = ctypes.wintypes.HANDLE
    handle = kernel.CreateMutexW(None, False, "Global\\AuloudBook-" + key)
    if not handle:
        raise ctypes.WinError(ctypes.get_last_error())
    mutex = ctypes.wintypes.HANDLE(handle)
    try:
        # WAIT_OBJECT_0 or WAIT_ABANDONED (previous owner crashed).
        if kernel.WaitForSingleObject(mutex, 10_000) not in (0, 0x80):
            raise WorkLockError(f"{LOCK_FILENAME}: work-lock-held: cannot enter book guard")
        try:
            yield
        finally:
            kernel.ReleaseMutex(mutex)
    finally:
        kernel.CloseHandle(mutex)


def _regular_lock(path: Path) -> os.stat_result:
    info = path.lstat()
    if (
        not stat.S_ISREG(info.st_mode)
        or info.st_nlink != 1
        or getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT
    ):
        raise WorkLockError(f"{path.name}: work-lock-held: unsafe lock file")
    return info


def _holder(path: Path) -> dict[str, Any] | None:
    """Return live owner, None for stale, raise for absent or uncertain locks."""
    info = _regular_lock(path)
    data = _read_lock(path)
    if data is None:
        if info.st_size == 0 and time.time() - info.st_mtime >= 30:
            return None
        raise WorkLockError(f"{path.name}: work-lock-held: unreadable lock")
    pid = data.get("pid")
    if not isinstance(pid, int) or isinstance(pid, bool) or not 0 < pid <= 0xFFFFFFFF:
        raise WorkLockError(f"{path.name}: work-lock-held: unknown owner")
    if _pid_alive(pid, started_at=data.get("started_at")):
        return data
    return None


def work_lock_held(folder: Path) -> bool:
    """Read-only snapshot. Writers repeat this check under the OS guard."""
    try:
        return _holder(folder / LOCK_FILENAME) is not None
    except FileNotFoundError:
        return False
    except (OSError, WorkLockError):
        return True


def acquire_work_lock(work_dir: Path | str, *, cmd: str = "") -> WorkLock:
    """Take a book lock. Only nested non-maintenance work may re-enter."""
    folder = Path(work_dir)
    path = folder / LOCK_FILENAME
    pid = os.getpid()
    if cmd not in (PRUNE_COMMAND, CAST_COMMAND):
        folder.mkdir(parents=True, exist_ok=True)
    try:
        with _guard(folder):
            try:
                holder = _holder(path)
            except FileNotFoundError:
                pass
            else:
                if holder is not None:
                    if (
                        holder["pid"] == pid
                        and holder.get("thread") == threading.get_ident()
                        and cmd not in (PRUNE_COMMAND, CAST_COMMAND)
                        and holder.get("cmd") not in (PRUNE_COMMAND, CAST_COMMAND)
                    ):
                        return WorkLock(folder, path, pid, owned=False)
                    raise WorkLockError(
                        f"{path.name}: work-lock-held: book is locked by pid {holder['pid']} "
                        f"(cmd {holder.get('cmd') or '?'})"
                    )
                path.unlink()
            token = uuid.uuid4().hex
            mine = {
                "pid": pid,
                "thread": threading.get_ident(),
                "started_at": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
                "cmd": cmd,
                "token": token,
            }
            with path.open("x", encoding="utf-8") as handle:
                handle.write(json.dumps(mine, sort_keys=True) + "\n")
            return WorkLock(folder, path, pid, token=token)
    except OSError as exc:
        raise WorkLockError(f"{path.name}: work-lock-held: {exc}") from exc
