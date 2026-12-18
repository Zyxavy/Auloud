import hashlib
import json
import sys

import numpy as np
import pytest

from audio import native


@pytest.fixture(params=["native", "numpy"])
def backend(request, monkeypatch):
    if request.param == "numpy":
        monkeypatch.setattr(native, "_library", lambda: None)
    elif not native.available():
        pytest.skip("Build scribe-core in release mode for native parity")


def test_parity(backend):
    rng = np.random.default_rng(62)
    samples = rng.uniform(-2, 2, 150003).astype(np.float32)
    samples[:7] = [-2, -1, -0.5, 0, 0.5, 1, 2]
    samples.flags.writeable = False
    assert native.peak(samples) == float(np.abs(samples).max())
    for voice, chapter in [(1, 1), (1.234567, 0.7654321), (0, 1)]:
        scaled = samples * np.float32(voice) * np.float32(chapter)
        expected = (np.clip(scaled, -1, 1) * 32767).astype("<i2").tobytes()
        assert native.pcm16(samples, voice, chapter) == expected
    assert native.peak(samples[:0]) == 0
    assert native.pcm16(samples[:0], 1, 1) == b""


def test_invalid_audio(backend):
    for samples in [
        np.zeros(2),
        np.zeros((1, 2), np.float32),
        np.zeros(6, np.float32)[::2],
        np.array([0, np.nan], np.float32),
        np.array([-np.inf], np.float32),
    ]:
        with pytest.raises(ValueError):
            native.peak(samples)
        with pytest.raises(ValueError):
            native.pcm16(samples, 1, 1)
    loud = np.array([np.finfo(np.float32).max], np.float32)
    for gains in [(2, 0), (1, 2), (np.nan, 1), (1, np.inf), (1e50, 0)]:
        with pytest.raises(ValueError):
            native.pcm16(loud, *gains)


def test_packaged_library_requires_manifest(tmp_path, monkeypatch):
    helper = tmp_path / "helper"
    helper.mkdir()
    monkeypatch.setattr(sys, "executable", str(helper / "python" / "python.exe"))
    monkeypatch.setenv("SCRIBE_AUDIO_LIBRARY", str(tmp_path / "other.dll"))
    dll = helper / "scribe_core.dll"
    dll.write_bytes(b"test")
    assert native._library_path() is None
    manifest = helper / "helper-manifest.json"
    entry = {"path": dll.name, "bytes": 4, "sha256": hashlib.sha256(b"test").hexdigest()}
    manifest.write_text(json.dumps({"files": [entry]}))
    assert native._library_path() == dll
    dll.write_bytes(b"edit")
    assert native._library_path() is None
    dll.write_bytes(b"test")
    entry["bytes"] = 5
    manifest.write_text(json.dumps({"files": [entry]}))
    assert native._library_path() is None


def test_short_native_result(monkeypatch):
    class Short:
        def scribe_pcm16(self, *args):
            return 1

    monkeypatch.setattr(native, "_library", Short)
    with pytest.raises(RuntimeError, match="1 of 2"):
        native.pcm16(np.zeros(2, np.float32), 1, 1)
