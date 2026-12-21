# SPDX-License-Identifier: Apache-2.0
"""Build and test the isolated P10 (#75) Rust segmentation prototype and Android JNI libraries."""

import argparse
import os
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
RUST_SRC = HERE / "segmenter.rs"
JNI_SRC = HERE / "jni_bridge.c"
LIB_NAME = "auloud_p10_seg"

TARGETS = {
    "arm64-v8a": ("aarch64-linux-android", "aarch64-linux-android24"),
    "armeabi-v7a": ("armv7-linux-androideabi", "armv7a-linux-androideabi24"),
}


def run(cmd):
    print("+", " ".join(str(part) for part in cmd), flush=True)
    subprocess.run(cmd, check=True)


def rustc_cmd(toolchain):
    return ["rustc", f"+{toolchain}"] if toolchain else ["rustc"]


def detect_android_toolchain(explicit, rust_targets):
    if explicit:
        return explicit
    candidates = [None]
    probe = subprocess.run(
        ["rustup", "toolchain", "list"],
        capture_output=True,
        text=True,
        check=False,
    )
    if probe.returncode == 0:
        for line in probe.stdout.splitlines():
            name = line.strip().split()[0] if line.strip() else ""
            if name and name not in candidates:
                candidates.append(name)
    for cand in candidates:
        res = subprocess.run(
            [*rustc_cmd(cand), "--print", "sysroot"],
            capture_output=True,
            text=True,
            check=False,
        )
        if res.returncode != 0:
            continue
        sysroot = Path(res.stdout.strip())
        if all((sysroot / "lib/rustlib" / t / "lib").is_dir() for t in rust_targets):
            return cand
    raise RuntimeError(
        "No rustc toolchain sysroot has all required Android targets installed: "
        + ", ".join(rust_targets)
    )


def find_ndk(explicit):
    if explicit:
        ndk = Path(explicit)
        if ndk.is_dir():
            return ndk
        raise FileNotFoundError(f"NDK directory not found: {ndk}")
    env_ndk = os.environ.get("ANDROID_NDK_HOME")
    if env_ndk and Path(env_ndk).is_dir():
        return Path(env_ndk)
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk = os.environ.get(var)
        if not sdk:
            continue
        pinned = Path(sdk) / "ndk/28.2.13676358"
        if pinned.is_dir():
            return pinned
        ndk_root = Path(sdk) / "ndk"
        if ndk_root.is_dir():
            versions = sorted(p for p in ndk_root.iterdir() if p.is_dir())
            if versions:
                return versions[-1]
    raise FileNotFoundError("Android NDK not found; set ANDROID_HOME or pass --ndk")


def find_clang(ndk):
    pattern = "*/bin/clang.exe" if os.name == "nt" else "*/bin/clang"
    matches = sorted((ndk / "toolchains/llvm/prebuilt").glob(pattern))
    if not matches:
        raise FileNotFoundError(f"NDK clang not found under {ndk}")
    return matches[-1]


def run_host_tests(out_dir, toolchain):
    host_dir = out_dir / "host"
    host_dir.mkdir(parents=True, exist_ok=True)
    exe = host_dir / ("segmenter_test.exe" if os.name == "nt" else "segmenter_test")
    run(
        [
            *rustc_cmd(toolchain),
            "--edition=2021",
            "--test",
            "-D",
            "warnings",
            str(RUST_SRC),
            "-o",
            str(exe),
        ]
    )
    run([str(exe)])


def build_android_abi(out_dir, abi, ndk, toolchain):
    rust_target, clang_target = TARGETS[abi]
    clang = find_clang(ndk)
    obj_dir = out_dir / "obj" / abi
    lib_dir = out_dir / "jniLibs" / abi
    obj_dir.mkdir(parents=True, exist_ok=True)
    lib_dir.mkdir(parents=True, exist_ok=True)

    archive = obj_dir / f"lib{LIB_NAME}.a"
    shared = lib_dir / f"lib{LIB_NAME}.so"

    run(
        [
            *rustc_cmd(toolchain),
            "--edition=2021",
            "--crate-type=staticlib",
            "-O",
            "-C",
            "panic=abort",
            "-D",
            "warnings",
            "--target",
            rust_target,
            str(RUST_SRC),
            "-o",
            str(archive),
        ]
    )
    run(
        [
            str(clang),
            "-std=c11",
            f"--target={clang_target}",
            "-shared",
            "-fPIC",
            "-O2",
            "-Wall",
            "-Wextra",
            "-Werror",
            str(JNI_SRC),
            str(archive),
            "-Wl,--exclude-libs,ALL",
            "-Wl,--gc-sections",
            "-Wl,--strip-all",
            "-Wl,-z,max-page-size=16384",
            "-Wl,--no-undefined",
            "-ldl",
            "-lm",
            "-llog",
            "-o",
            str(shared),
        ]
    )
    return shared


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--abi",
        choices=("all", "arm64-v8a", "armeabi-v7a"),
        default="all",
        help="Android ABI(s) to build (default: all)",
    )
    parser.add_argument(
        "--out",
        type=Path,
        default=HERE / "out",
        help="Output directory (default: player/tools/p10/out)",
    )
    parser.add_argument(
        "--ndk",
        default=None,
        help="Explicit Android NDK directory",
    )
    parser.add_argument(
        "--toolchain",
        default=None,
        help="Explicit rustup toolchain for Android cross-compilation",
    )
    parser.add_argument(
        "--test-only",
        action="store_true",
        help="Only compile and run host rustc --test",
    )
    parser.add_argument(
        "--skip-tests",
        action="store_true",
        help="Skip host rustc --test",
    )
    args = parser.parse_args()
    out_dir = args.out.resolve()

    if not args.skip_tests:
        run_host_tests(out_dir, None)
    if args.test_only:
        return 0

    abis = list(TARGETS) if args.abi == "all" else [args.abi]
    rust_targets = [TARGETS[abi][0] for abi in abis]
    toolchain = detect_android_toolchain(args.toolchain, rust_targets)
    ndk = find_ndk(args.ndk)

    built = []
    for abi in abis:
        so = build_android_abi(out_dir, abi, ndk, toolchain)
        built.append((abi, so, so.stat().st_size))

    print("\nBuilt JNI libraries:")
    for abi, path, size in built:
        print(f"  {abi}: {path} ({size} bytes)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
