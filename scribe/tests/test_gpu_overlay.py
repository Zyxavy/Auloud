# SPDX-License-Identifier: AGPL-3.0-or-later
from __future__ import annotations

import json
import os
import subprocess
from pathlib import Path
from types import SimpleNamespace

import pytest

PACKAGES = {
    "onnxruntime-gpu": "1.29.0",
    "nvidia-cublas-cu12": "12.9.2.10",
    "nvidia-cudnn-cu12": "9.27.0.42",
    "nvidia-cuda-runtime-cu12": "12.9.79",
    "nvidia-cuda-nvrtc-cu12": "12.9.86",
}


def write_requirements(path: Path) -> Path:
    path.write_text(
        "".join(
            f"{name}=={version} --hash=sha256:{'a' * 64}\n" for name, version in PACKAGES.items()
        ),
        encoding="utf-8",
    )
    return path


def write_wheels(target: Path) -> None:
    for name, version in PACKAGES.items():
        info = target / f"{name.replace('-', '_')}-{version}.dist-info"
        info.mkdir(parents=True)
        (info / "METADATA").write_text(f"Name: {name}\nVersion: {version}\n", encoding="utf-8")


def test_manifest_matches_packaged_pins(tmp_path: Path) -> None:
    from gpu_overlay import GpuOverlay

    overlay = GpuOverlay(
        tmp_path / "overlay", write_requirements(tmp_path / "gpu-requirements.txt")
    )
    assert overlay.status() == "none"
    overlay.path.mkdir()
    assert overlay.status() == "broken"
    write_wheels(overlay.site_packages)
    manifest = overlay.path / "overlay-manifest.json"
    manifest.write_text(json.dumps({"packages": PACKAGES}), encoding="utf-8")
    assert overlay.status() == "installed"
    manifest.write_text(
        json.dumps({"packages": PACKAGES | {"onnxruntime-gpu": "0"}}), encoding="utf-8"
    )
    assert overlay.status() == "broken"


def test_pip_installs_only_hash_checked_binary_wheels(tmp_path: Path) -> None:
    from gpu_overlay import GpuOverlay

    requirements = write_requirements(tmp_path / "gpu-requirements.txt")
    overlay = GpuOverlay(tmp_path / "overlay", requirements)
    argv = overlay.pip_argv()
    assert "--require-hashes" in argv
    assert "--no-deps" in argv
    assert argv[argv.index("--only-binary") + 1] == ":all:"
    assert argv[argv.index("--target") + 1] == str(overlay.partial)
    assert argv[argv.index("--requirement") + 1] == str(requirements)


def test_loaded_overlay_is_removed_after_restart(tmp_path: Path, monkeypatch) -> None:
    import sys
    from gpu_overlay import GpuOverlay, REMOVE_PENDING

    overlay = GpuOverlay(
        tmp_path / "overlay", write_requirements(tmp_path / "gpu-requirements.txt")
    )
    overlay.prepare("job")
    write_wheels(overlay.partial)
    overlay.finish("job")
    monkeypatch.setattr(sys, "path", [str(overlay.site_packages), *sys.path])
    overlay.remove()
    assert (overlay.path / REMOVE_PENDING).is_file()
    assert overlay.status() == "none"
    assert overlay.site_packages.is_dir()
    sys.path.remove(str(overlay.site_packages))
    overlay.finish_pending_removal()
    assert not overlay.path.exists()


@pytest.mark.skipif(os.name != "nt", reason="Windows wheel layout")
def test_nvidia_dll_lookup_follows_the_imported_overlay(tmp_path: Path, monkeypatch) -> None:
    import device
    from gpu_overlay import MANIFEST

    overlay = tmp_path / "gpu-overlay"
    site = overlay / "site-packages"
    bin_dir = site / "nvidia" / "cudnn" / "bin"
    bin_dir.mkdir(parents=True)
    (overlay / MANIFEST).touch()
    origin = site / "onnxruntime" / "__init__.py"
    monkeypatch.setattr(device, "find_spec", lambda _: SimpleNamespace(origin=str(origin)))
    assert device._nvidia_dll_dirs() == [str(bin_dir)]


@pytest.mark.parametrize(
    "executable, code, output, expected",
    [
        (None, 0, "", (False, None)),
        ("nvidia-smi", 1, "driver error", (False, None)),
        ("nvidia-smi", 0, "GPU 0: NVIDIA Test\nGPU 1: Another", (True, "GPU 0: NVIDIA Test")),
    ],
)
def test_detection(monkeypatch, executable, code, output, expected) -> None:
    import gpu_overlay

    monkeypatch.setattr(gpu_overlay.shutil, "which", lambda _: executable)
    monkeypatch.setattr(
        gpu_overlay.subprocess,
        "run",
        lambda argv, **kw: subprocess.CompletedProcess(argv, code, output),
    )
    assert gpu_overlay.detect_gpu() == expected
