# Auloud Scribe: turns ebooks into multi-voice audiobooks (PC tool).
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

"""Opt-in packed speech cache behavior on synthetic audio."""

import io
import sqlite3
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing

import numpy as np
import pytest
import soundfile as sf

from tts import cache, packed_cache

RATE = 24_000


class Voice:
    engine_version = "test"
    sample_rate = RATE

    def __init__(self):
        self.calls = 0

    def synth(self, text, voice, speed):
        self.calls += 1
        return np.linspace(-0.9, 0.9, RATE, dtype=np.float32)


def test_packed_resume_and_loose_read_through(tmp_path, monkeypatch):
    voice = Voice()

    def speak(text):
        return cache.get_or_synth(voice, text, "test", 1, 0, tmp_path)

    monkeypatch.delenv("SCRIBE_CACHE_FORMAT", raising=False)
    legacy = speak("legacy")
    (loose,) = tmp_path.glob("*.flac")
    assert sf.info(loose).subtype == "PCM_24"
    monkeypatch.setenv("SCRIBE_CACHE_FORMAT", "sqlite16")
    np.testing.assert_allclose(speak("legacy"), legacy, atol=1e-6)
    assert packed_cache.disk_bytes(tmp_path) == 0
    cold = speak("new")
    warm = speak("new")
    assert warm.dtype == np.float32
    np.testing.assert_allclose(warm, cold, atol=1 / 32768)
    assert voice.calls == 2
    ((key, size, _),) = packed_cache.entries(tmp_path)
    assert cache.cached_audio(tmp_path, key, RATE)
    blob = packed_cache.read(tmp_path, key)
    assert len(blob) == size
    assert sf.info(io.BytesIO(blob)).subtype == "PCM_16"
    assert not cache.cache_path(tmp_path, key).exists()

    packed_cache.store(tmp_path, [(key, b"broken")])
    assert not cache.cached_audio(tmp_path, key, RATE)
    speak("new")
    assert cache.cached_audio(tmp_path, key, RATE)
    assert voice.calls == 3


def test_unreadable_database_keeps_loose_resume(tmp_path, monkeypatch):
    monkeypatch.setenv("SCRIBE_CACHE_FORMAT", "sqlite16")
    db = tmp_path / packed_cache.DB_NAME
    db.write_bytes(b"unreadable" * 100)
    engine = Voice()
    for _ in range(2):
        cache.get_or_synth(engine, "resume", "voice", 1, 0, tmp_path)
    assert engine.calls == 1
    assert db.read_bytes() == b"unreadable" * 100


def test_frame_rollback_and_disk_reclamation(tmp_path):
    packed_cache.store(tmp_path, [("keep", b"speech")])
    with closing(sqlite3.connect(tmp_path / packed_cache.DB_NAME)) as db:
        assert db.execute("PRAGMA journal_mode").fetchone() == ("wal",)
        assert db.execute("PRAGMA auto_vacuum").fetchone() == (2,)
        db.execute(
            "CREATE TRIGGER interrupt BEFORE INSERT ON speech WHEN NEW.key='fail' "
            "BEGIN SELECT RAISE(ABORT, 'interrupted'); END"
        )
    with pytest.raises(sqlite3.IntegrityError):
        packed_cache.store(tmp_path, [("first", b"one"), ("fail", b"two")])
    assert packed_cache.read(tmp_path, "first") is None
    packed_cache.store(tmp_path, [("large", bytes(1024 * 1024))])
    before = packed_cache.disk_bytes(tmp_path)
    assert packed_cache.evict(tmp_path, ["large"]) == 1
    assert packed_cache.disk_bytes(tmp_path) < before // 2
    assert packed_cache.read(tmp_path, "keep") == b"speech"
    assert [key for key, _, _ in packed_cache.entries(tmp_path)] == ["keep"]
    assert {path.name for path in tmp_path.iterdir()} == {packed_cache.DB_NAME}


def test_concurrent_frames_survive(tmp_path):
    packed_cache.store(tmp_path, [("seed", b"existing")])

    def publish(index):
        packed_cache.store(tmp_path, [(str(index), b"speech"), ("shared", b"voice")])

    with ThreadPoolExecutor(max_workers=4) as pool:
        list(pool.map(publish, range(20)))
    assert len(packed_cache.entries(tmp_path)) == 22
