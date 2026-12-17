"""Build the opt-in Android JNI library or its Windows JVM test equivalent."""

import argparse
import os
import subprocess
from pathlib import Path

PLAYER = Path(__file__).resolve().parents[1]
RUST = PLAYER.parent / "scribe-rs"
BRIDGE = PLAYER / "app/src/main/cpp/sentence.c"
TARGETS = {
    "arm64-v8a": ("aarch64-linux-android", "aarch64-linux-android24"),
    "armeabi-v7a": ("armv7-linux-androideabi", "armv7a-linux-androideabi24"),
}


def run(*args):
    subprocess.run(args, cwd=RUST, check=True)


def android(out, abi, ndk):
    rust, target = TARGETS[abi]
    clang = next(
        (ndk / "toolchains/llvm/prebuilt").glob(
            "*/bin/clang.exe" if os.name == "nt" else "*/bin/clang"
        )
    )
    run(
        "cargo",
        "build",
        "--release",
        "--locked",
        "-p",
        "player-audio",
        "--target",
        rust,
    )
    archive = (
        RUST
        / os.environ.get("CARGO_TARGET_DIR", "target")
        / rust
        / "release/libplayer_audio.a"
    )
    out.mkdir(exist_ok=True, parents=True)
    run(
        clang,
        "--target=" + target,
        "-shared",
        "-fPIC",
        "-O2",
        BRIDGE,
        archive,
        "-Wl,--exclude-libs,ALL",
        "-Wl,--gc-sections",
        "-Wl,-z,max-page-size=16384",
        "-Wl,--no-undefined",
        "-ldl",
        "-lm",
        "-llog",
        "-o",
        out / "libauloud_audio.so",
    )


def windows(out):
    include = Path(os.environ["JAVA_HOME"]) / "include"
    out.mkdir(exist_ok=True, parents=True)
    archive = out / "libplayer_audio.a"
    run(
        "rustc",
        "+stable-x86_64-pc-windows-gnu",
        "--edition=2021",
        "--crate-type=staticlib",
        "-O",
        "player-audio/src/lib.rs",
        "-o",
        archive,
    )
    run(
        "gcc",
        "-shared",
        "-O2",
        "-I",
        include,
        "-I",
        include / "win32",
        BRIDGE,
        archive,
        "-lws2_32",
        "-luserenv",
        "-lbcrypt",
        "-lntdll",
        "-o",
        out / "auloud_audio.dll",
    )


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--windows", action="store_true")
    parser.add_argument("--tab-e", action="store_true")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    output = args.out.resolve()
    if args.windows:
        windows(output)
    else:
        ndk = Path(os.environ["ANDROID_HOME"]) / "ndk/28.2.13676358"
        for abi in ["armeabi-v7a"] if args.tab_e else TARGETS:
            android(output / abi, abi, ndk)
