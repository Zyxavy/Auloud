# SPDX-License-Identifier: AGPL-3.0-or-later

import hashlib
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path
from zipfile import ZipFile

import pytest

pytestmark = pytest.mark.skipif(sys.platform != "win32", reason="Windows installer tooling")
SCRIPTS = Path(__file__).resolve().parents[2] / "scribe-rs/scribe-app/scripts"


def powershell(script, *args):
    # Windows PowerShell needs its own module locations when CI runs under pwsh.
    env = os.environ.copy()
    env.pop("PSMODULEPATH", None)
    return subprocess.run(
        ["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script, *args],
        env=env,
        capture_output=True,
        text=True,
        timeout=60,
    )


def put(path: Path, contents="fixture"):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(contents, encoding="utf-8")
    return hashlib.sha256(path.read_bytes()).hexdigest()


def test_installed_files_must_match_both_manifests(tmp_path):
    helper = tmp_path / "helper"
    licenses = tmp_path / "licenses"
    put(tmp_path / "scribe-app.exe")
    names = (
        "python/python.exe",
        "ffmpeg/ffmpeg.exe",
        "ffmpeg/ffprobe.exe",
        "gpu-requirements.txt",
        "scribe-orchestrator.exe",
    )
    files = [{"path": name, "sha256": put(helper / name)} for name in names]
    manifest = {
        "variant": "cpu",
        "files": files,
        "scribe": {"version": "1.0"},
        "orchestrator": {"profile": "release", "version": "1.0", "sha256": files[-1]["sha256"]},
    }
    put(helper / "helper-manifest.json", json.dumps(manifest))
    docs = ("NOTICE.txt", "SOURCE_OFFER.txt", "THIRD_PARTY_LICENSES.txt", "sbom.cdx.json")
    put(licenses / "MANIFEST.sha256", "".join(f"{put(licenses / n)}  {n}\n" for n in docs))
    args = SCRIPTS / "check-install.ps1", "-InstallDir", tmp_path
    success = powershell(*args)
    assert success.returncode == 0, success.stderr
    for path in (helper / names[0], licenses / docs[0], helper / "scribe-orchestrator.exe"):
        put(path, "changed")
        failure = powershell(*args)
        assert failure.returncode != 0 and "SHA-256 mismatch" in failure.stderr
        put(path)
    for field, invalid in (("version", "0.9"), ("profile", "debug"), ("sha256", "0" * 64)):
        changed = dict(manifest["orchestrator"], **{field: invalid})
        put(helper / "helper-manifest.json", json.dumps(dict(manifest, orchestrator=changed)))
        failure = powershell(*args)
        assert failure.returncode != 0 and "release orchestrator" in failure.stderr


def test_release_checks_both_signers_and_lists_every_upload(tmp_path):
    app = tmp_path / "scribe-rs/scribe-app"
    script = app / "scripts/stage-release.ps1"
    script.parent.mkdir(parents=True)
    shutil.copyfile(SCRIPTS / script.name, script)
    put(app / "package.json", '{"version":"1.2.3"}')
    put(app / "src-tauri/resources/licenses/MANIFEST.sha256")
    put(tmp_path / "scribe-rs/target/release/bundle/nsis/Auloud Scribe_1.2.3_x64-setup.exe")
    put(tmp_path / "scribe/LICENSE")
    for name in ("LICENSE", "LICENSE.full", "NOTICE", "NOTICE.full"):
        put(tmp_path / "player" / name)
    for flavor in ("core", "full"):
        build = tmp_path / f"player/app/build/outputs/apk/{flavor}/release"
        apk = f"app-{flavor}-release.apk"
        put(build / apk, flavor)
        put(
            build / "output-metadata.json",
            json.dumps(
                {
                    "applicationId": "app.auloud.player",
                    "variantName": f"{flavor}Release",
                    "elements": [{"outputFile": apk, "versionName": "4.5.6", "versionCode": 7}],
                }
            ),
        )
    signer = tmp_path / "apksigner.cmd"
    expected = "a" * 64
    args = script, "-SignerSha256", expected, "-ApkSigner", signer, "-Destination"
    for full_digest, name in (("b" * 64, "wrong"), (expected, "correct")):
        put(
            signer,
            f"""@echo off
set digest={expected}
if "%~nx3"=="Auloud-Player-4.5.6-full.apk" set digest={full_digest}
echo Signer #1 certificate SHA-256 digest: %digest%
exit /b 0
""",
        )
        out = tmp_path / name
        result = powershell(*args, out)
        checksum = out / "SHA256SUMS.txt"
        if full_digest != expected:
            assert result.returncode != 0 and "Unexpected signer" in result.stderr
            assert not checksum.exists()
            continue
        assert result.returncode == 0, result.stderr
        expected_assets = {
            "Auloud-Scribe-1.2.3-x64-setup.exe",
            "Scribe-licenses.zip",
            "Scribe-LICENSE.txt",
            "Auloud-Player-4.5.6-full.apk",
            "Auloud-Player-4.5.6-core.apk",
            "Player-core-LICENSE.txt",
            "Player-core-NOTICE.txt",
            "Player-full-LICENSE.txt",
            "Player-full-NOTICE.txt",
        }
        assert set(checksum.read_text().splitlines()) == {
            f"{hashlib.sha256((out / file).read_bytes()).hexdigest()}  {file}"
            for file in expected_assets
        }
        with ZipFile(out / "Scribe-licenses.zip") as archive:
            assert any(entry.endswith("MANIFEST.sha256") for entry in archive.namelist())
        assert powershell(*args, out).returncode != 0
