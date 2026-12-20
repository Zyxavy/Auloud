# SPDX-License-Identifier: Apache-2.0
"""Reproducible P10 (#75) Scribe-vs-Rust segmentation comparison over shared fixtures.

Compiles ``player/tools/p10/segmenter.rs`` into a temporary host ``cdylib``,
loads it via ``ctypes``, verifies exact UTF-16 vs UTF-8 C ABI boundary parity,
and compares against Scribe's real ``scribe/text/sentences.py`` over all shared
``spec/fixtures/ingest-parity/*.json`` paragraphs and ``spec/fixtures/dialogue-cases.json``.

Exit 1 signals an invalid result. Exit 2 signals valid output that differs from Scribe.
Run with the Scribe virtualenv
    scribe\\.venv\\Scripts\\python.exe player/tools/p10/compare_scribe.py
"""

from __future__ import annotations

import argparse
import ctypes
import json
import os
import subprocess
import sys
import tempfile
from collections.abc import Callable, Sequence
from dataclasses import dataclass
from itertools import pairwise
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[2]
RUST_SRC = HERE / "segmenter.rs"
SCRIBE_DIR = REPO_ROOT / "scribe"
INGEST_PARITY_DIR = REPO_ROOT / "spec" / "fixtures" / "ingest-parity"
DIALOGUE_CASES_PATH = REPO_ROOT / "spec" / "fixtures" / "dialogue-cases.json"

EXPECTED_ABI_VERSION = 1
UTF16_ENCODING = "utf-16-le" if sys.byteorder == "little" else "utf-16-be"


@dataclass(frozen=True)
class FixtureCase:
    id: str
    source: str
    file: str
    text: str


def load_scribe_splitter() -> Callable[[str], Sequence[object]]:
    scribe_str = str(SCRIBE_DIR)
    if scribe_str not in sys.path:
        sys.path.insert(0, scribe_str)
    try:
        from text import sentences as scribe_sentences
    except ModuleNotFoundError as exc:
        raise SystemExit(
            f"Failed to import Scribe ({exc}). Run this script with scribe/.venv, e.g.:\n"
            r"  scribe\.venv\Scripts\python.exe player/tools/p10/compare_scribe.py"
        ) from exc
    expected = (SCRIBE_DIR / "text" / "sentences.py").resolve()
    actual = Path(scribe_sentences.__file__).resolve()
    if actual != expected:
        raise RuntimeError(f"Expected real {expected}, imported {actual}")
    return scribe_sentences.split_paragraph


def load_fixtures() -> list[FixtureCase]:
    cases: list[FixtureCase] = []

    for path in sorted(INGEST_PARITY_DIR.glob("*.json")):
        if path.name == "sources.json":
            continue
        data = json.loads(path.read_text(encoding="utf-8"))
        fixture_name = data["source"]["fixture"]
        rel = path.relative_to(REPO_ROOT).as_posix()
        for chapter in data["chapters"]:
            ch_idx = chapter["index"]
            for block in chapter["blocks"]:
                if block.get("type") not in ("para", "quote"):
                    continue
                cases.append(
                    FixtureCase(
                        id=f"ingest-parity:{fixture_name}:ch{ch_idx}:b{block['id']}",
                        source="ingest-parity",
                        file=rel,
                        text=block["text"],
                    )
                )

    dialogue_data = json.loads(DIALOGUE_CASES_PATH.read_text(encoding="utf-8"))
    dialogue_rel = DIALOGUE_CASES_PATH.relative_to(REPO_ROOT).as_posix()
    for case in dialogue_data["cases"]:
        case_id = case["id"]
        for para_idx, text in enumerate(case["input"]):
            cases.append(
                FixtureCase(
                    id=f"dialogue-cases:{case_id}:p{para_idx}",
                    source="dialogue-cases",
                    file=dialogue_rel,
                    text=text,
                )
            )

    ids = [c.id for c in cases]
    if len(ids) != len(set(ids)):
        raise RuntimeError("Duplicate fixture case IDs detected")
    return cases


def cdylib_filename() -> str:
    if os.name == "nt":
        return "p10_seg.dll"
    if sys.platform == "darwin":
        return "libp10_seg.dylib"
    return "libp10_seg.so"


def compile_cdylib(out_path: Path) -> None:
    subprocess.run(
        [
            "rustc",
            "--edition=2021",
            "--crate-type=cdylib",
            "-O",
            "-D",
            "warnings",
            str(RUST_SRC),
            "-o",
            str(out_path),
        ],
        check=True,
    )


def unload_cdylib(lib: ctypes.CDLL) -> None:
    if os.name == "nt":
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.FreeLibrary.argtypes = [ctypes.c_void_p]
        kernel32.FreeLibrary.restype = ctypes.c_int
        kernel32.FreeLibrary(ctypes.c_void_p(lib._handle))


def configure_abi(lib: ctypes.CDLL) -> int:
    lib.p10_abi_version.argtypes = []
    lib.p10_abi_version.restype = ctypes.c_uint32

    lib.p10_segment_utf16.argtypes = [
        ctypes.POINTER(ctypes.c_uint16),
        ctypes.c_size_t,
        ctypes.POINTER(ctypes.c_uint32),
        ctypes.c_size_t,
    ]
    lib.p10_segment_utf16.restype = ctypes.c_int32

    lib.p10_segment_utf8.argtypes = [
        ctypes.POINTER(ctypes.c_uint8),
        ctypes.c_size_t,
        ctypes.POINTER(ctypes.c_uint32),
        ctypes.c_size_t,
    ]
    lib.p10_segment_utf8.restype = ctypes.c_int32

    return int(lib.p10_abi_version())


def call_segment(func, buf, length: int) -> list[int]:
    count = int(func(buf, length, None, 0))
    if count < 0:
        raise RuntimeError(f"Rust C ABI returned error code {count}")
    if count == 0:
        return []
    out = (ctypes.c_uint32 * count)()
    written = int(func(buf, length, out, count))
    if written != count:
        raise RuntimeError(f"Rust C ABI retry mismatch: expected {count}, got {written}")
    return [int(out[i]) for i in range(count)]


def segment_utf16(lib: ctypes.CDLL, raw_u16: bytes) -> list[int]:
    u16_len = len(raw_u16) // 2
    buf = (ctypes.c_uint16 * u16_len).from_buffer_copy(raw_u16) if u16_len else None
    return call_segment(lib.p10_segment_utf16, buf, u16_len)


def segment_utf8(lib: ctypes.CDLL, text: str) -> list[int]:
    raw_u8 = text.encode("utf-8")
    u8_len = len(raw_u8)
    buf = (ctypes.c_uint8 * u8_len).from_buffer_copy(raw_u8) if u8_len else None
    return call_segment(lib.p10_segment_utf8, buf, u8_len)


def sentences_to_utf16_bounds(sentences: Sequence[str]) -> list[int]:
    if not sentences:
        return []
    bounds = [0]
    offset = 0
    for sentence in sentences:
        offset += len(sentence.encode(UTF16_ENCODING)) // 2
        bounds.append(offset)
    return bounds


def valid_bounds(bounds: Sequence[int], u16_len: int, blank: bool) -> bool:
    if blank:
        return len(bounds) == 0
    return (
        len(bounds) >= 2
        and bounds[0] == 0
        and bounds[-1] == u16_len
        and all(a < b for a, b in pairwise(bounds))
    )


def slice_utf16(raw_u16: bytes, bounds: Sequence[int]) -> list[str]:
    return [raw_u16[start * 2 : end * 2].decode(UTF16_ENCODING) for start, end in pairwise(bounds)]


def compare_all(lib: ctypes.CDLL, abi_version: int) -> dict[str, object]:
    split_paragraph = load_scribe_splitter()
    fixtures = load_fixtures()

    by_source: dict[str, int] = {}
    utf16_vs_utf8_matches = 0
    utf16_vs_utf8_mismatches: list[dict[str, object]] = []
    invalid_bounds_count = 0
    round_trip_failures = 0
    scribe_vs_rust_exact_matches = 0
    mismatches: list[dict[str, object]] = []

    for case in fixtures:
        by_source[case.source] = by_source.get(case.source, 0) + 1
        raw_u16 = case.text.encode(UTF16_ENCODING)
        u16_len = len(raw_u16) // 2
        blank = not case.text.strip()

        rust_utf16_bounds = segment_utf16(lib, raw_u16)
        rust_utf8_bounds = segment_utf8(lib, case.text)

        utf16_ok = valid_bounds(rust_utf16_bounds, u16_len, blank)
        utf8_ok = valid_bounds(rust_utf8_bounds, u16_len, blank)
        if not (utf16_ok and utf8_ok):
            invalid_bounds_count += 1

        if rust_utf16_bounds == rust_utf8_bounds:
            utf16_vs_utf8_matches += 1
        else:
            utf16_vs_utf8_mismatches.append(
                {
                    "id": case.id,
                    "source": case.source,
                    "file": case.file,
                    "utf16_bounds": rust_utf16_bounds,
                    "utf8_bounds": rust_utf8_bounds,
                }
            )

        scribe_sentences = [s.text for s in split_paragraph(case.text)]
        scribe_bounds = sentences_to_utf16_bounds(scribe_sentences)
        rust_sentences = slice_utf16(raw_u16, rust_utf16_bounds) if utf16_ok else []

        scribe_rt_ok = (
            (scribe_sentences == []) if blank else ("".join(scribe_sentences) == case.text)
        )
        rust_rt_ok = (
            (rust_sentences == []) if blank else (utf16_ok and "".join(rust_sentences) == case.text)
        )
        if not (scribe_rt_ok and rust_rt_ok):
            round_trip_failures += 1

        exact = (
            utf16_ok
            and utf8_ok
            and scribe_rt_ok
            and rust_rt_ok
            and rust_utf16_bounds == rust_utf8_bounds
            and scribe_bounds == rust_utf16_bounds
            and scribe_sentences == rust_sentences
        )
        if exact:
            scribe_vs_rust_exact_matches += 1
        else:
            mismatches.append(
                {
                    "id": case.id,
                    "source": case.source,
                    "file": case.file,
                    "input": case.text,
                    "utf16_len": u16_len,
                    "scribe_bounds_utf16": scribe_bounds,
                    "rust_utf16_bounds": rust_utf16_bounds,
                    "rust_utf8_bounds": rust_utf8_bounds,
                    "scribe_sentences": scribe_sentences,
                    "rust_sentences": rust_sentences,
                    "scribe_round_trip_ok": scribe_rt_ok,
                    "rust_round_trip_ok": rust_rt_ok,
                }
            )

    return {
        "abi_version": abi_version,
        "counts": {
            "total": len(fixtures),
            "by_source": by_source,
            "utf16_vs_utf8_exact_matches": utf16_vs_utf8_matches,
            "utf16_vs_utf8_mismatches": len(utf16_vs_utf8_mismatches),
            "invalid_bounds": invalid_bounds_count,
            "round_trip_failures": round_trip_failures,
            "scribe_vs_rust_exact_matches": scribe_vs_rust_exact_matches,
            "scribe_vs_rust_mismatches": len(mismatches),
        },
        "utf16_vs_utf8_mismatches": utf16_vs_utf8_mismatches,
        "mismatches": mismatches,
    }


def main() -> int:
    argparse.ArgumentParser(description=__doc__).parse_args()

    with tempfile.TemporaryDirectory(prefix="p10_compare_") as tmp:
        lib_path = Path(tmp) / cdylib_filename()
        compile_cdylib(lib_path)
        lib = ctypes.CDLL(str(lib_path))
        try:
            abi_version = configure_abi(lib)
            if abi_version != EXPECTED_ABI_VERSION:
                raise RuntimeError(
                    f"Unexpected P10 ABI version {abi_version} (expected {EXPECTED_ABI_VERSION})"
                )
            report = compare_all(lib, abi_version)
        finally:
            unload_cdylib(lib)

    print(json.dumps(report, indent=2, ensure_ascii=True))
    counts = report["counts"]
    if (
        counts["utf16_vs_utf8_mismatches"]
        or counts["invalid_bounds"]
        or counts["round_trip_failures"]
    ):
        return 1
    return 2 if counts["scribe_vs_rust_mismatches"] else 0


if __name__ == "__main__":
    sys.exit(main())
