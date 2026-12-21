"""P12 synthetic exports. From scribe run uv run python dev/bench_p12_export.py --out FILE.

Each JSONL line checkpoints a complete pair. Use a new file for each revision.
Build times include the writer's gate. Explicit validation is timed separately.
Cold means an empty workspace, not an empty OS file cache or a fresh process.
"""

import argparse
import hashlib
import json
import os
import sys
from pathlib import Path
from tempfile import TemporaryDirectory
from time import perf_counter

import numpy as np

from bench_stream_export import fixture

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from build import BuildError, run_build
from bundle.models import ChapterFile
from bundle.validate import validate_bundle
from draft import book_id_for_file
from tts import packed_cache
from tts.base import TTSEngine

FORMATS = ("loose", "sqlite16")
PAIRS = 5


class Engine(TTSEngine):
    sample_rate = 24_000
    engine_version = "p12-harmonics-1"

    def __init__(self):
        self.calls = []

    def synth(self, text, voice, speed):
        self.calls.append((text, voice, speed))
        seed = hashlib.sha256(text.encode()).digest()
        t = np.arange(24_000 + seed[0] * 48) / self.sample_rate
        phase = 2 * np.pi * (110 + seed[1] / 3) * t + np.sin(25 * t)
        envelope = np.sin(np.pi * t / t[-1]) * (0.3 + 0.1 * np.sin(19 * t))
        return (envelope * (np.sin(phase) + 0.35 * np.sin(2 * phase))).astype("f")


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def publication(work, bundle):
    private = work / "render/audio"
    duplicate = 0
    for name in ("ch001.mp3", "ch002.mp3"):
        source, published = private / name, bundle / "audio" / name
        before = digest(source)
        assert before == digest(published) and not source.samefile(published)
        duplicate += source.stat().st_size
        with published.open("r+b") as stream:
            first = stream.read(1)[0]
            stream.seek(0)
            stream.write(bytes([first ^ 1]))
        assert digest(published) != before and digest(source) == before
        source.unlink()
    return {"duplicate_logical_bytes": duplicate, "isolated_edits": 2}


def benchmark(book, root, fmt):
    os.environ["SCRIBE_CACHE_FORMAT"] = fmt
    book_id, _ = book_id_for_file(book)
    records = {}
    cold_calls = []
    for phase in ("cold", "warm", "after_cleanup", "interrupted", "resume"):
        recovery = phase in ("interrupted", "resume")
        workspace = root / ("recovery" if recovery else "main")
        work = workspace / book_id
        bundle = root / phase
        engine = Engine()
        start = perf_counter()
        try:
            result = run_build(
                book,
                work_root=workspace,
                out_dir=bundle,
                engine=engine,
                strict=True,
                show_progress=False,
                workers=1,
                force_chapters=[1, 2] if phase == "warm" else None,
                fail_after=1 if phase == "interrupted" else None,
            )
        except BuildError as exc:
            if phase != "interrupted" or "simulated failure after 1 chapter" not in str(exc):
                raise
            result = None
        elapsed = perf_counter() - start
        calls = len(engine.calls)
        cache = work / "cache"
        loose = list(cache.glob("*.flac"))
        packed = packed_cache.entries(cache)
        if phase == "cold":
            cold_calls = engine.calls
            assert calls == len(set(cold_calls)) and calls >= 180
        expected = calls if phase == "interrupted" else len(cold_calls)
        assert (len(loose), len(packed)) == ((expected, 0) if fmt == "loose" else (0, expected))
        row = records[phase] = dict(
            build_s=elapsed,
            synth_calls=calls,
            loose_entries=len(loose),
            packed_entries=len(packed),
            cache_logical_bytes=sum(p.stat().st_size for p in loose)
            + packed_cache.disk_bytes(cache),
        )
        if phase == "interrupted":
            assert result is None and not (bundle / "manifest.json").exists()
            assert 0 < calls < len(cold_calls) and engine.calls == cold_calls[:calls]
            assert not (work / "render/audio/ch002.mp3").exists()
            row["first_mp3"] = digest(work / "render/audio/ch001.mp3")
            continue

        start = perf_counter()
        validation = validate_bundle(bundle)
        row["validate_s"] = perf_counter() - start
        assert validation.ok, validation.errors
        assert not result.failed and not result.omitted_sentences
        resume = phase == "resume"
        assert (result.rendered, result.skipped) == ((1, 1) if resume else (2, 0))
        paths = [bundle / f"text/ch{i:03}.json" for i in (1, 2)]
        chapters = [
            ChapterFile.from_dict(json.loads(p.read_bytes())).sentences_in_order() for p in paths
        ]
        counts = [len(sentences) for sentences in chapters]
        if phase == "cold":
            # The cache key preserves paragraph-final spacing in this single-voice book.
            first, second = ({s.text for s in sentences} for sentences in chapters)
            assert [len(first), len(second)] == counts, "Expected unique text within each chapter"
            expected_hits = len(first & second)
            assert result.cache_hits == expected_hits > 0, (
                f"{fmt} cold hits={result.cache_hits}, shared sentences={expected_hits}"
            )
        if resume:
            expected_calls = counts[1] - expected_hits
            stopped = records["interrupted"]
            assert calls == expected_calls == len(cold_calls) - stopped["synth_calls"], (
                f"{fmt} resume calls={calls}, expected={expected_calls}, "
                f"cold={len(cold_calls)}, interrupted={stopped['synth_calls']}"
            )
            assert result.cache_hits == expected_hits, (
                f"{fmt} resume hits={result.cache_hits}, expected={expected_hits}"
            )
        assert sum(counts) == result.total_sentences
        assert result.cache_misses == calls
        assert result.cache_hits + calls == (counts[1] if resume else sum(counts))
        row.update(
            validated=True,
            rendered=result.rendered,
            skipped=result.skipped,
            hits=result.cache_hits,
            misses=result.cache_misses,
            sentences=counts,
            audio_ms=result.total_audio_ms,
            timed_text=[digest(p) for p in paths],
            mp3=[digest(bundle / f"audio/ch{i:03}.mp3") for i in (1, 2)],
        )
        assert row["timed_text"] == records["cold"]["timed_text"]
        if resume:
            assert engine.calls == cold_calls[stopped["synth_calls"] :], (
                f"{fmt} resumed synthesis requests differ from the cold run"
            )
            assert row["mp3"][0] == stopped["first_mp3"], f"{fmt} resume changed chapter 1"
            assert row["mp3"] == records["cold"]["mp3"], (
                f"{fmt} resume changed MP3 chapters {changed(records['cold'], row)}"
            )
        elif phase != "cold":
            assert calls == 0
        if phase == "warm":
            row.update(publication(work, bundle))
            row["changed_from_cold"] = changed(records["cold"], row)
        if phase == "after_cleanup":
            assert row["mp3"] == records["warm"]["mp3"]
    return records


def changed(a, b):
    return [i for i, (x, y) in enumerate(zip(a["mp3"], b["mp3"], strict=True), 1) if x != y]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", required=True, type=Path)
    args = parser.parse_args()
    if not __debug__:
        parser.error("Run without -O so benchmark assertions are active")
    os.environ["SCRIBE_CACHE_MAX_GB"] = "5"
    os.environ.pop("SCRIBE_RANGE_TRACE", None)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with args.out.open("a+b") as log, TemporaryDirectory() as tmp:
        log.seek(0)
        completed = 0
        for line in log:
            if not line.endswith(b"\n") and line.startswith(b'{"p12_pair": '):
                log.truncate(log.tell() - len(line))
                break
            prior = json.loads(line)
            completed += 1
            if prior.get("p12_pair") != completed or set(prior["runs"]) != set(FORMATS):
                parser.error("Expected consecutive P12 export pairs")
        book = Path(tmp) / "book.epub"
        fixture(book)
        for index in range(completed, PAIRS):
            order = FORMATS[::-1] if index % 2 else FORMATS
            runs = {}
            for fmt in order:
                with TemporaryDirectory(dir=tmp) as folder:
                    runs[fmt] = benchmark(book, Path(folder), fmt)
            differences = {}
            for phase in ("cold", "warm", "after_cleanup", "resume"):
                a, b = (runs[fmt][phase] for fmt in FORMATS)
                assert a["timed_text"] == b["timed_text"] and a["audio_ms"] == b["audio_ms"]
                differences[phase] = changed(a, b)
            pair = dict(p12_pair=index + 1, order=order, runs=runs, changed_mp3=differences)
            log.write((json.dumps(pair) + "\n").encode())
            log.flush()
            print(f"Saved pair {index + 1}/{PAIRS}", flush=True)


if __name__ == "__main__":
    main()
