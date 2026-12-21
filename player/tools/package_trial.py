"""Measure one preinstalled P9 release on a dedicated Android device."""

import argparse
import hashlib
import json
import re
import subprocess
import time
from pathlib import Path
from zipfile import ZipFile

PACKAGE = "app.auloud.player.packbench"
ACTIVITY = f"{PACKAGE}/app.auloud.player.MainActivity"


def inspect_apk(path):
    with ZipFile(path) as apk:
        tables = [f for f in apk.infolist() if f.filename.startswith("org/bouncycastle/pqc/")]
        libs = [f for f in apk.infolist() if f.filename.endswith(".so")]
        if not libs or "assets/dexopt/baseline.prof" not in apk.namelist():
            raise ValueError(f"Missing libraries or profile in {path}")
        return {
            "apk_bytes": path.stat().st_size,
            "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
            "profile_bytes": apk.getinfo("assets/dexopt/baseline.prof").file_size,
            "table_bytes": sum(f.compress_size for f in tables),
            "native_apk_bytes": sum(f.compress_size for f in libs),
            "native_raw_bytes": sum(f.file_size for f in libs),
            "abis": sorted({f.filename.split("/")[1] for f in libs}),
        }


def launch_time(output, expected):
    fields = dict(re.findall(r"^([A-Za-z]+): (.+)$", output, re.MULTILINE))
    if (
        fields.get("Status") != "ok"
        or fields.get("Activity") != ACTIVITY
        or fields.get("LaunchState") != expected
        or int(fields.get("TotalTime", "0")) <= 0
    ):
        raise ValueError(f"Unexpected {expected} launch: {output}")
    return int(fields["TotalTime"])


def measure(serial, apk, profile, *, keep_awake=False):
    def shell(*args):
        return subprocess.run(
            ["adb", "-s", serial, "shell", *args],
            capture_output=True,
            check=True,
            timeout=120,
            text=True,
        ).stdout.strip()

    info = inspect_apk(apk)
    installed = shell("pm", "path", PACKAGE).removeprefix("package:")
    if (
        not installed.endswith("/base.apk")
        or shell("sha256sum", installed).split()[0] != info["sha256"]
    ):
        raise ValueError("Installed package does not match the requested release")
    shell("am", "force-stop", PACKAGE)
    if profile:
        result = shell(
            "am",
            "broadcast",
            "-a",
            "androidx.profileinstaller.action.INSTALL_PROFILE",
            "-n",
            f"{PACKAGE}/androidx.profileinstaller.ProfileInstallReceiver",
        )
        if "result=1," not in result and not result.endswith("result=1"):
            raise ValueError(result)
    mode = "speed-profile" if profile else "verify"
    if "Success" not in shell("cmd", "package", "compile", "-m", mode, "-f", PACKAGE):
        raise ValueError("Package compilation failed")
    dex = shell("dumpsys", "package", PACKAGE)
    if f"status={mode}]" not in dex:
        raise ValueError(f"Missing compiler state {mode}")
    time.sleep(2)
    main = [
        "-a",
        "android.intent.action.MAIN",
        "-c",
        "android.intent.category.LAUNCHER",
        "-n",
        ACTIVITY,
    ]
    cold = launch_time(shell("am", "start", "-S", "-W", *main), "COLD")
    time.sleep(1)
    pid = shell("pidof", PACKAGE)
    warm = launch_time(shell("am", "start", "-W", "-f", "0x10008000", *main), "WARM")
    time.sleep(1)
    if not pid or shell("pidof", PACKAGE) != pid:
        raise ValueError("Warm launch changed process")
    memory = shell("dumpsys", "meminfo", PACKAGE)
    pss = re.search(r"TOTAL PSS:\s*(\d+)", memory)
    if not pss:
        raise ValueError("Missing PSS")
    if keep_awake:
        focus = shell("dumpsys", "window")
        if not any(
            "mCurrentFocus=" in line and PACKAGE + "/" in line for line in focus.splitlines()
        ):
            raise ValueError("Trial app lost focus")
        # Reset the idle timer after sampling, without changing device settings.
        shell("input", "keyevent", "KEYCODE_SHIFT_LEFT")
    output = shell(
        "am",
        "instrument",
        "-w",
        "-r",
        f"{PACKAGE}.test/app.auloud.player.FootprintProbe",
    )
    if "INSTRUMENTATION_CODE: -1" not in output or "P9_STORAGE " not in output:
        raise ValueError(output)
    storage = json.JSONDecoder().raw_decode(output.split("P9_STORAGE ")[1])[0]
    if len(info["abis"]) == 1 and storage["arm64"] != (info["abis"][0] == "arm64-v8a"):
        raise ValueError("Installed process bitness differs from the selected ABI")
    return dict(
        info,
        **storage,
        model=shell("getprop", "ro.product.model"),
        sdk=int(shell("getprop", "ro.build.version.sdk")),
        mode=mode,
        cold_ms=cold,
        warm_ms=warm,
        warm_pss_kb=int(pss.group(1)),
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--serial", help="Measure an already installed isolated release")
    parser.add_argument("--profile", action="store_true")
    parser.add_argument(
        "--keep-awake",
        action="store_true",
        help="Send Shift to the focused trial activity after sampling",
    )
    args = parser.parse_args()
    if args.profile and not args.serial:
        parser.error("--profile requires --serial")
    print(
        json.dumps(
            measure(args.serial, args.apk, args.profile, keep_awake=args.keep_awake)
            if args.serial
            else inspect_apk(args.apk)
        )
    )
