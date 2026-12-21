"""Optional Scribe DSP library with bounded NumPy scratch space."""

import ctypes as ct
import hashlib
import json
import os
import sys
from functools import cache
from pathlib import Path

import numpy as np

_BLOCK = 65536


def _library_path() -> Path | None:
    python = Path(sys.executable).parent
    helper = python.parent
    manifest = helper / "helper-manifest.json"
    if python.name.lower() == "python" and (helper.name.lower() == "helper" or manifest.is_file()):
        dll = helper / "scribe_core.dll"
        try:
            files = json.loads(manifest.read_bytes())["files"]
            (entry,) = (item for item in files if item["path"] == dll.name)
            if entry["bytes"] != dll.stat().st_size:
                return None
            with dll.open("rb") as stream:
                digest = hashlib.file_digest(stream, "sha256").hexdigest()
            return dll if digest == entry["sha256"] else None
        except (OSError, ValueError, KeyError, TypeError):
            return None

    override = os.environ.get("SCRIBE_AUDIO_LIBRARY")
    if override:
        return Path(override).absolute()
    root = Path(__file__).resolve().parents[2]
    if not (root / "scribe-rs" / "Cargo.toml").is_file():
        return None
    name = {"win32": "scribe_core.dll", "darwin": "libscribe_core.dylib"}.get(
        sys.platform, "libscribe_core.so"
    )
    return root / "scribe-rs" / "target" / "release" / name


@cache
def _library() -> ct.CDLL | None:
    path = _library_path()
    if path is None or not path.is_file():
        return None
    try:
        lib = ct.CDLL(str(path))
        lib.scribe_peak.argtypes = [ct.c_void_p, ct.c_size_t, ct.POINTER(ct.c_float)]
        lib.scribe_peak.restype = ct.c_ssize_t
        lib.scribe_pcm16.argtypes = [
            ct.c_void_p,
            ct.c_size_t,
            ct.c_float,
            ct.c_float,
            ct.c_void_p,
            ct.c_size_t,
        ]
        lib.scribe_pcm16.restype = ct.c_ssize_t
        inspect = getattr(lib, "scribe_inspect_speech", None)
        if inspect is not None:
            inspect.argtypes = [
                ct.c_void_p,
                ct.c_size_t,
                ct.c_double,
                ct.c_size_t,
                ct.c_size_t,
                ct.c_double,
                ct.c_bool,
            ]
            inspect.restype = ct.c_int32
        return lib
    except (OSError, AttributeError):
        return None


def available() -> bool:
    return _library() is not None


def speech_mask(
    samples: np.ndarray, speed: float, metrics: tuple[int, int, float, bool]
) -> int | None:
    inspect = getattr(_library(), "scribe_inspect_speech", None)
    if inspect is None or not samples.flags.aligned:
        return None
    _validate(samples)
    mask = inspect(samples.ctypes.data, samples.size, speed, *metrics)
    return mask if mask >= 0 else None


def _validate(samples: np.ndarray) -> None:
    if (
        not isinstance(samples, np.ndarray)
        or samples.dtype != np.float32
        or samples.ndim != 1
        or not samples.flags.c_contiguous
        or not samples.flags.aligned
    ):
        raise ValueError("Expected an aligned contiguous 1D float32 array")


def _check_count(count: int, expected: int) -> None:
    if count < 0:
        raise ValueError("Non-finite audio or gain overflow")
    if count != expected:
        raise RuntimeError(f"Native audio processed {count} of {expected} samples")


def peak(samples: np.ndarray) -> float:
    _validate(samples)
    lib = _library()
    if lib is not None:
        level = ct.c_float()
        count = lib.scribe_peak(samples.ctypes.data, samples.size, ct.byref(level))
        _check_count(count, samples.size)
        return level.value

    result = 0.0
    for start in range(0, samples.size, _BLOCK):
        value = np.abs(samples[start : start + _BLOCK]).max()
        if not np.isfinite(value):
            raise ValueError("Non-finite audio")
        result = max(result, float(value))
    return result


def pcm16(samples: np.ndarray, voice_gain: float, chapter_gain: float) -> bytes:
    _validate(samples)
    with np.errstate(over="ignore"):
        voice, chapter = np.float32(voice_gain), np.float32(chapter_gain)
    if not np.isfinite(voice) or not np.isfinite(chapter):
        raise ValueError("Non-finite gain or gain overflow")
    output = np.empty(samples.size, dtype="<i2")
    lib = _library()
    if lib is not None:
        count = lib.scribe_pcm16(
            samples.ctypes.data, samples.size, voice, chapter, output.ctypes.data, output.size
        )
        _check_count(count, samples.size)
    else:
        with np.errstate(over="ignore", invalid="ignore"):
            for start in range(0, samples.size, _BLOCK):
                block = slice(start, start + _BLOCK)
                scaled = samples[block] * voice * chapter
                if not np.isfinite(scaled).all():
                    raise ValueError("Non-finite audio or gain overflow")
                output[block] = np.clip(scaled, -1, 1) * 32767
    return output.tobytes()
