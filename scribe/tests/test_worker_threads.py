# Auloud Scribe - turns ebooks into multi-voice audiobooks (PC tool).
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
"""RP1: worker.py synthesizes one synth_batch on N threads (--threads 1..8)."""

from __future__ import annotations

import subprocess
import sys
import threading
import time
from pathlib import Path

import numpy as np
import pytest

import worker
from bundle.writer import VOICE_PITCH
from tts.base import TTSEngine
from tts.cache import cache_key, get_or_synth

SCRIBE_DIR = Path(__file__).resolve().parents[1]


class SlowEngine(TTSEngine):
    """Sleeps per call and records how many synth calls overlap."""

    def __init__(self, delay: float = 0.05, fail_on: str = "") -> None:
        self.delay = delay
        self.fail_on = fail_on
        self.active = 0
        self.peak = 0
        self._guard = threading.Lock()

    @property
    def sample_rate(self) -> int:
        return 24_000

    @property
    def engine_version(self) -> str:
        return "slow-1"

    def synth(self, text: str, voice: str, speed: float) -> np.ndarray:
        with self._guard:
            self.active += 1
            self.peak = max(self.peak, self.active)
        try:
            time.sleep(self.delay)
            if self.fail_on and self.fail_on in text:
                raise RuntimeError(f"engine refused {text}")
            return np.full((len(text) * 10,), 0.25, dtype=np.float32)
        finally:
            with self._guard:
                self.active -= 1


def _frame(texts: list[str], voice: str = "af_test") -> dict:
    return {
        "items": [
            {"index": i, "text": t, "voice": voice, "speed": 1.0}
            for i, t in enumerate(texts)
        ]
    }


TEXTS = [f"sentence number {i} for the batch." for i in range(6)]


def test_threads1_matches_serial(tmp_path: Path) -> None:
    serial_dir = tmp_path / "serial"
    threaded_dir = tmp_path / "threaded"
    serial, serial_err = worker._synth_batch(SlowEngine(0), serial_dir, _frame(TEXTS), 1)
    threaded, threaded_err = worker._synth_batch(
        SlowEngine(0), threaded_dir, _frame(TEXTS), 4
    )
    assert serial_err is None and threaded_err is None
    assert len(serial) == len(TEXTS)
    def without_paths(rows):
        return [{k: v for k, v in r.items() if k != "audio_path"} for r in rows]

    assert without_paths(serial) == without_paths(threaded)
    for row in serial:
        assert row["cache_key"] == cache_key(
            TEXTS[row["index"]], "af_test", 1.0, VOICE_PITCH, "slow-1"
        )
        assert row["cache_hit"] is False
        assert row["audio_path"].endswith(f"{row['cache_key']}.flac")


def test_threads4_runs_concurrently_and_keeps_order(tmp_path: Path) -> None:
    engine = SlowEngine(0.1)
    results, err = worker._synth_batch(engine, tmp_path, _frame(TEXTS), 4)
    assert err is None
    assert engine.peak >= 2
    assert [r["index"] for r in results] == list(range(len(TEXTS)))


def test_threads4_first_error_aborts_batch(tmp_path: Path) -> None:
    texts = ["fine one.", "boom here.", "fine two.", "fine three."]
    results, err = worker._synth_batch(
        SlowEngine(0.02, fail_on="boom"), tmp_path, _frame(texts), 4
    )
    assert results == []
    assert "engine refused boom here." in err


def test_duplicate_text_in_batch_is_safe(tmp_path: Path) -> None:
    frame = _frame(["same line.", "same line."])
    results, err = worker._synth_batch(SlowEngine(0.05), tmp_path, frame, 4)
    assert err is None
    assert len(results) == 2
    assert results[0]["cache_key"] == results[1]["cache_key"]
    assert results[0]["audio_path"] == results[1]["audio_path"]
    path = Path(results[0]["audio_path"])
    assert path.is_file()
    assert list(tmp_path.glob(".*.tmp-*")) == []
    # The stored entry decodes: a fresh engine gets a hit and never synthesizes.
    fresh = SlowEngine(0)
    audio = get_or_synth(fresh, "same line.", "af_test", 1.0, VOICE_PITCH, tmp_path)
    assert fresh.active == 0 and audio.size == len("same line.") * 10


@pytest.mark.parametrize("threads", [1, 4])
def test_packed_frame_retries_as_a_unit(tmp_path, monkeypatch, threads):
    monkeypatch.setenv("SCRIBE_CACHE_FORMAT", "sqlite16")
    frame = _frame(["first.", "first.", "last."])
    rows, error = worker._synth_batch(SlowEngine(0, "last"), tmp_path, frame, threads)
    assert error and not rows

    rows, error = worker._synth_batch(SlowEngine(0), tmp_path, frame, threads)
    assert error is None
    assert sum(row["cache_hit"] for row in rows) == 1
    assert not list(tmp_path.glob("*.flac"))

    warm, error = worker._synth_batch(SlowEngine(0, "."), tmp_path, frame, threads)
    assert error is None
    assert len(warm) == 3 and all(row["cache_hit"] for row in warm)


def test_bad_thread_count_rejected(tmp_path: Path) -> None:
    for bad in ("0", "9"):
        proc = subprocess.run(
            [sys.executable, "worker.py", "--threads", bad],
            cwd=SCRIBE_DIR,
            capture_output=True,
            text=True,
            timeout=60,
        )
        assert proc.returncode != 0, bad
        assert "--threads" in proc.stderr, bad
    with pytest.raises(ValueError, match="threads"):
        worker._synth_batch(SlowEngine(0), tmp_path, _frame(TEXTS), 0)
