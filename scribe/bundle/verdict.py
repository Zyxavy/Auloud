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

"""Display-only validation records for workspace bundles. Never skip a check."""

import hashlib
import json
import os
import stat
from contextlib import suppress
from pathlib import Path
from tempfile import NamedTemporaryFile

from bundle.validate import ValidationResult, validate_bundle

# Bump for changes to validation rules or the file fingerprint.
VERDICT_VERSION = 2

if os.name == "nt":
    import ctypes
    import msvcrt

    class _FileBasicInfo(ctypes.Structure):
        _fields_ = [
            ("CreationTime", ctypes.c_int64),
            ("LastAccessTime", ctypes.c_int64),
            ("LastWriteTime", ctypes.c_int64),
            ("ChangeTime", ctypes.c_int64),
            ("FileAttributes", ctypes.c_uint32),
        ]


def _change_stamp(path: Path, info: os.stat_result) -> int | str:
    if os.name != "nt":
        return info.st_ctime_ns
    # Windows st_ctime is creation time. Only trust independent change
    # timestamps on filesystems that track them, even after os.utime().
    with path.open("rb") as stream:
        handle = ctypes.c_void_p(msvcrt.get_osfhandle(stream.fileno()))
        kernel = ctypes.windll.kernel32
        fs = ctypes.create_unicode_buffer(32)
        basic = _FileBasicInfo()
        if (
            kernel.GetVolumeInformationByHandleW(handle, None, 0, None, None, None, fs, len(fs))
            and fs.value in ("NTFS", "ReFS")
            and kernel.GetFileInformationByHandleEx(
                handle, 0, ctypes.byref(basic), ctypes.sizeof(basic)
            )
            and basic.ChangeTime > 0
        ):
            return basic.ChangeTime
        return hashlib.file_digest(stream, "sha256").hexdigest()


def record_path(bundle: Path) -> Path:
    return bundle.with_name(f".{bundle.name}.validation.json")


def _is_link(info: os.stat_result) -> bool:
    return stat.S_ISLNK(info.st_mode) or bool(
        getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT
    )


def snapshot(bundle: Path) -> dict | None:
    """Include added and removed files, even when the manifest is unchanged."""
    if bundle.parent.name.lower() != "bundles":
        return None
    files = {}
    pending = [bundle]
    try:
        if _is_link(bundle.lstat()):
            return None
        while pending:
            folder = pending.pop()
            with os.scandir(folder) as entries:
                for entry in entries:
                    info = entry.stat(follow_symlinks=False)
                    if _is_link(info):
                        return None
                    path = folder / entry.name
                    if stat.S_ISDIR(info.st_mode):
                        pending.append(path)
                        continue
                    files[path.relative_to(bundle).as_posix()] = [
                        info.st_size,
                        info.st_mtime_ns,
                        _change_stamp(path, info),
                        info.st_ino,
                    ]
        digest = hashlib.sha256((bundle / "manifest.json").read_bytes()).hexdigest()
    except OSError:
        return None
    return {"version": VERDICT_VERSION, "manifest_sha256": digest, "files": files}


def remember(bundle: Path, before: dict | None, result: ValidationResult) -> None:
    """Publish only if the files still match the pre-validation snapshot."""
    if before is None or before != snapshot(bundle):
        return
    target = record_path(bundle)
    temp = None
    try:
        with NamedTemporaryFile(dir=bundle.parent, delete=False) as stream:
            temp = Path(stream.name)
            stream.write(json.dumps({**before, "errors": result.errors}).encode())
        os.replace(temp, target)
    except OSError:
        # An unwritable cache must not block validation or publication.
        if temp is not None:
            with suppress(OSError):
                temp.unlink()


def validate_and_record(bundle: Path, *, probe=None) -> ValidationResult:
    before = snapshot(bundle)
    result = validate_bundle(bundle, probe=probe)
    remember(bundle, before, result)
    return result


def last_validation(bundle: Path) -> ValidationResult | None:
    try:
        data = json.loads(record_path(bundle).read_bytes())
    except (OSError, ValueError, RecursionError):
        return None
    if not isinstance(data, dict) or data.get("version") != VERDICT_VERSION:
        return None
    errors = data.pop("errors", None)
    if not isinstance(errors, list) or not all(isinstance(e, str) for e in errors):
        return None
    return ValidationResult(errors) if data == snapshot(bundle) else None
