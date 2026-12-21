# Auloud Scribe turns ebooks into multi-voice audiobooks (PC tool).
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

import json

import numpy as np
import pytest

from dev import bench_worker_batches as bench


def test_result_signatures_capture_order_and_pcm(tmp_path, monkeypatch):
    chapters = [{"index": 1, "sentences": [{"sid": 1}, {"sid": 2}]}]
    file = tmp_path / "build_results.json"
    results = [
        {
            "index": index,
            "cache_key": f"key-{index}",
            "duration_ms": 400 * index,
            "audio_path": f"{index}.flac",
            "sample_rate": 24000,
            "cache_hit": index == 2,
        }
        for index in (1, 2)
    ]
    payload = {"chapters": [{"index": 1, "results": results}]}
    file.write_text(json.dumps(payload), encoding="utf-8")
    monkeypatch.setattr(
        bench,
        "_read_cached",
        lambda path, rate: np.full(rate * 2 * int(path.stem) // 5, 1.0, np.float32),
    )
    signatures, hits = bench.inspect_results(file, chapters)
    assert hits == 1
    assert [signature["cache_key"] for signature in signatures] == ["key-1", "key-2"]
    assert [signature["duration_ms"] for signature in signatures] == [400, 800]
    assert signatures[0]["pcm_sha256"] != signatures[1]["pcm_sha256"]

    results.reverse()
    file.write_text(json.dumps(payload), encoding="utf-8")
    with pytest.raises(RuntimeError, match="Sentence order"):
        bench.inspect_results(file, chapters)
