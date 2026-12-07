# SPDX-License-Identifier: AGPL-3.0-or-later
"""Install the optional CUDA wheels alongside, outside the helper runtime."""

from __future__ import annotations

import importlib.metadata
import json
import re
import shutil
import stat
import subprocess
import sys
from pathlib import Path

LICENSE_URL = "https://docs.nvidia.com/cuda/eula/index.html"
MANIFEST = "overlay-manifest.json"
REMOVE_PENDING = ".remove-on-restart"
_OWNER = ".setup-job"
GPU_PACKAGES = frozenset(
    {
        "onnxruntime-gpu",
        "nvidia-cublas-cu12",
        "nvidia-cudnn-cu12",
        "nvidia-cuda-runtime-cu12",
        "nvidia-cuda-nvrtc-cu12",
    }
)
_PIN = re.compile(r"^([a-z0-9-]+)==([^\s;\\]+)", re.MULTILINE)


def detect_gpu() -> tuple[bool, str | None]:
    executable = shutil.which("nvidia-smi")
    if executable is None:
        return False, None
    try:
        result = subprocess.run(
            [executable, "-L"],
            capture_output=True,
            text=True,
            errors="replace",
            timeout=10,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
    except (OSError, subprocess.TimeoutExpired):
        return False, None
    lines = result.stdout.strip().splitlines() if result.returncode == 0 else []
    return (True, lines[0]) if lines else (False, None)


def requirements_path() -> Path:
    # Bundle layout: <helper>/python/python.exe and <helper>/gpu-requirements.txt.
    return Path(sys.executable).parent.parent / "gpu-requirements.txt"


def _linked(path: Path) -> bool:
    try:
        info = path.lstat()
    except FileNotFoundError:
        return False
    return stat.S_ISLNK(info.st_mode) or bool(
        getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT
    )


def _discard(path: Path) -> None:
    if _linked(path):
        raise OSError(f"GPU overlay directory is a link: {path}")
    if path.exists():
        shutil.rmtree(path)


class GpuOverlay:
    def __init__(self, path: Path, requirements: Path) -> None:
        if not path.is_absolute() or path == path.parent or path.name in ("", ".."):
            raise ValueError("GPU overlay must be an absolute, dedicated directory")
        self.path = path.parent.resolve() / path.name
        self.requirements = requirements
        self.partial = self.path.with_name(self.path.name + ".partial")
        self.site_packages = self.path / "site-packages"

    def check_workspace(self, workspace: Path) -> None:
        for target in (self.path, self.partial):
            for protected in (workspace.resolve(), Path(sys.prefix).resolve()):
                if protected.is_relative_to(target) or target.is_relative_to(protected):
                    raise ValueError(
                        "GPU overlay must be separate from the workspace and Python runtime"
                    )

    def pins(self) -> dict[str, str]:
        pins = dict(_PIN.findall(self.requirements.read_text(encoding="utf-8")))
        if pins.keys() != GPU_PACKAGES:
            raise ValueError("Packaged GPU requirements must pin the five CUDA distributions")
        return pins

    def active(self) -> bool:
        origin = getattr(sys.modules.get("onnxruntime"), "__file__", None)
        return bool(origin and Path(origin).resolve().is_relative_to(self.site_packages))

    def enabled_at_start(self) -> bool:
        return any(entry and Path(entry).resolve() == self.site_packages for entry in sys.path)

    def restart_required(self, status: str) -> bool:
        enabled = self.enabled_at_start()
        return (status == "installed" and not enabled) or (
            enabled and (self.path / REMOVE_PENDING).is_file()
        )

    def status(self) -> str:
        try:
            if _linked(self.path):
                return "broken"
            if not self.path.exists() or (self.path / REMOVE_PENDING).is_file():
                return "none"
            manifest = json.loads((self.path / MANIFEST).read_text(encoding="utf-8"))
            if self.site_packages.is_dir() and manifest.get("packages") == self.pins():
                return "installed"
        except (OSError, ValueError, AttributeError):
            pass
        return "broken"

    def pip_argv(self) -> list[str]:
        return [
            sys.executable,
            "-I",
            "-m",
            "pip",
            "--isolated",
            "--disable-pip-version-check",
            "install",
            "--require-hashes",
            "--no-deps",
            "--only-binary",
            ":all:",
            "--no-input",
            "--no-cache-dir",
            "--progress-bar",
            "off",
            "--target",
            str(self.partial),
            "--requirement",
            str(self.requirements),
        ]

    def prepare(self, job_id: str) -> None:
        self.pins()
        self.partial.mkdir(parents=True, exist_ok=False)
        try:
            (self.partial / _OWNER).write_text(job_id, encoding="ascii")
        except OSError:
            self.partial.rmdir()
            raise

    def owns_partial(self, job_id: str) -> bool:
        try:
            return (
                not _linked(self.partial)
                and (self.partial / _OWNER).read_text(encoding="ascii") == job_id
            )
        except (OSError, ValueError):
            return False

    def discard_partial(self, job_id: str) -> None:
        if self.owns_partial(job_id):
            backup = self.partial / ".previous"
            if backup.exists():
                backup.rename(self.path)
            _discard(self.partial)

    def finish(self, job_id: str) -> None:
        if not self.owns_partial(job_id):
            raise OSError("GPU staging directory is no longer owned by the job")
        pins = self.pins()
        installed = {
            (dist.metadata.get("Name") or "").lower().replace("_", "-"): dist.version
            for dist in importlib.metadata.distributions(path=[str(self.partial)])
        }
        if installed != pins:
            raise ValueError("Installed CUDA distributions do not match the packaged pins")
        if self.enabled_at_start() or _linked(self.path):
            raise OSError("Remove GPU support and restart the helper before reinstalling")
        contents = [item for item in self.partial.iterdir() if item.name != _OWNER]
        packages = self.partial / "site-packages"
        packages.mkdir()
        for item in contents:
            item.rename(packages / item.name)
        (self.partial / MANIFEST).write_text(
            json.dumps({"packages": pins}) + "\n", encoding="utf-8"
        )
        # Keep the previous tree intact until the replacement has verified.
        backup = self.partial / ".previous"
        had_overlay = self.path.exists()
        if had_overlay:
            self.path.rename(backup)
        try:
            self.partial.rename(self.path)
        except OSError:
            if had_overlay:
                backup.rename(self.path)
            raise
        if had_overlay:
            try:
                _discard(self.path / ".previous")
            except OSError:
                pass  # A locked backup can go with the overlay at removal.
        try:
            (self.path / _OWNER).unlink(missing_ok=True)
        except OSError:
            pass

    def remove(self) -> None:
        if _linked(self.path):
            raise OSError("GPU overlay directory is a link")
        if self.path.is_dir() and self.enabled_at_start():
            # Loaded DLLs can still be mapped after the last job finished.
            (self.path / REMOVE_PENDING).touch()
        else:
            _discard(self.path)

    def finish_pending_removal(self) -> None:
        if not _linked(self.path) and (self.path / REMOVE_PENDING).is_file():
            try:
                self.remove()
            except OSError:
                pass  # Another helper can still have this overlay open.
