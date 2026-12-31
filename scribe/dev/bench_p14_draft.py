"""From scribe run uv run --locked --extra ui python dev/bench_p14_draft.py --out FILE.

Each JSONL row contains a checked pair. --smoke runs one pair on the smaller book.
Wall time excludes setup and imports. Peak RSS includes imports in a fresh Python
process per operation. OS file caches stay warm. Export uses synthetic speech,
real ffmpeg and the normal writer validation gate.
"""

import argparse
import hashlib
import json
import shutil
import subprocess
import sys
from pathlib import Path
from tempfile import TemporaryDirectory
from time import perf_counter

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from bench_assembly import peak_rss_bytes
from bench_p11 import write_book

from build import run_build
from bundle.models import Block, ChapterFile, Sentence
from draft import book_id_for_file
from draft_store import IndexedChapters, read_script, write_script
from text.attribution import ATTRIBUTION_RULES_VERSION
from text.cast import default_multivoice_cast, write_cast
from text.dialogue_cast import read_draft_quotes
from tts.base import TTSEngine
from ui.books import get_book_detail
from cast_edit import apply_ops, mutate_cast, read_cast_state
from ui.cast import cast_impact

PARAGRAPHS = 20
SENTENCES = PARAGRAPHS * 6


def chapter(number):
    blocks = []
    for block in range(1, PARAGRAPHS + 1):
        lines = []
        for offset in range(6):
            sid = offset + 1 + (block - 1) * 6
            if number % 10 == 1 and offset in (1, 4):
                line = Sentence(
                    sid,
                    "Alice" if offset == 1 else "Bob",
                    f'"The ferry at pier {number} will leave at the sound of bell {sid}."',
                    kind="dialogue",
                    quote=dict(chapter=number, block=block, quote=1 if offset == 1 else 2),
                )
            else:
                line = Sentence(
                    sid,
                    "narrator",
                    f"On island {number} the crew carried crate {sid} past the old lighthouse "
                    "and down the stone steps to the last ferry of the evening.",
                )
            line.start_ms = line.end_ms = 0
            lines.append(line)
        blocks.append(Block(block, "para", sentences=lines))
    return ChapterFile("1.1", number, f"Island {number}", duration_ms=0, blocks=blocks)


def fixture(root, count):
    source = root / "islands.epub"
    write_book(
        source,
        "p14",
        "Islands",
        [
            (
                c.title,
                "".join("<p>" + " ".join(s.text for s in b.sentences) + "</p>" for b in c.blocks),
            )
            for c in map(chapter, range(1, count + 1))
        ],
    )
    book_id, sha = book_id_for_file(source)
    work = root / ".scribe" / book_id
    work.mkdir(parents=True)
    metadata = dict(
        book_id=book_id,
        source_sha256=sha,
        source_file=source.name,
        title="Islands",
        author="Auloud Benchmark",
        attribution_rules_version=ATTRIBUTION_RULES_VERSION,
    )
    script = work / "script.json"
    write_script(
        script, metadata, (chapter(i).to_dict(include_draft=True) for i in range(1, count + 1))
    )
    stat = script.stat()
    summary = dict(
        **metadata,
        chapter_count=count,
        total_sentences=count * SENTENCES,
        script_size=stat.st_size,
        script_mtime_ns=stat.st_mtime_ns,
    )
    (work / "draft_meta.json").write_text(json.dumps(summary), encoding="utf-8")
    return work


class Tone(TTSEngine):
    sample_rate = 24_000
    engine_version = "p14-tone"
    calls = 0

    def synth(self, text, voice, speed):
        if not self.calls:
            self.first = perf_counter()
            self.first_peak = peak_rss_bytes()
        self.calls += 1
        return (0.2 * np.sin(np.arange(4800) * 2 * np.pi * 220 / self.sample_rate)).astype("f")


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True).encode()).hexdigest()


def measure(work, task, count, first):
    root = work.parents[1]
    engine = Tone()
    metrics = {}
    start = perf_counter()
    if task == "open":
        detail = get_book_detail(root, work.name)
        elapsed = perf_counter() - start
        peak = peak_rss_bytes()
        assert detail["drafted"] and len(detail["chapters"]) == count
        assert detail["total_sentences"] == count * SENTENCES
        summary = dict(
            sentences=detail["total_sentences"], chapters_sha256=digest(detail["chapters"])
        )
    elif task == "cast":
        old, mtime, _ = read_cast_state(work)
        new = apply_ops(old, [dict(op="set_voice", character="Alice", voice="jf_alpha")])
        impact = cast_impact(old, new, read_script(work), work_dir=work)
        mutate_cast(root, work.name, replacement=new, expected_mtime=mtime)
        saved, _, _ = read_cast_state(work)
        quotes = read_draft_quotes(read_script(work))
        elapsed = perf_counter() - start
        peak = peak_rss_bytes()
        assert saved == new and len(quotes) == count // 10 * PARAGRAPHS * 2
        assert impact["chapters"] == list(range(1, count + 1, 10))
        assert impact["quotes"] == impact["sentences"] == len(quotes) // 2
        summary = dict(
            quotes=len(quotes),
            changed=impact["sentences"],
            impact_sha256=digest(impact),
            quotes_sha256=digest([q.payload() for q in quotes]),
        )
    else:
        bundle = root / "export"
        result = run_build(
            root / "islands.epub",
            work_root=work.parent,
            out_dir=bundle,
            chapters=f"{first}-{first + 19}",
            engine=engine,
            strict=True,
            show_progress=False,
        )
        elapsed = perf_counter() - start
        peak = peak_rss_bytes()
        metrics.update(startup_s=engine.first - start, startup_peak_bytes=engine.first_peak)
        assert result.rendered == 20 and not result.failed and not result.omitted_sentences
        assert engine.calls == 20 * SENTENCES
        manifest = json.loads((bundle / "manifest.json").read_bytes())
        chapters = manifest["chapters"]
        assert [c["source_index"] for c in chapters] == list(range(first, first + 20))
        text = [json.loads((bundle / c["text"]).read_bytes()) for c in chapters]
        summary = dict(calls=engine.calls, text_sha256=digest(text), voices=manifest["voices"])
    return dict(**metrics, wall_s=elapsed, peak_bytes=peak, summary=summary)


def benchmark(root, count, pairs, output):
    work = fixture(root, count)
    index = work / "script_meta.json"
    hidden = root / index.name
    first = 41 if count == 100 else 201
    cast = default_multivoice_cast()
    cast["characters"] = {
        "Alice": dict(voice="af_heart", speed=1.0),
        "Bob": dict(voice="am_adam", speed=1.0),
    }
    write_cast(work / "cast.yaml", cast)
    inputs = set(work.iterdir())
    for task in ("open", "cast", "export"):
        for pair in range(1, pairs + 1):
            order = ["legacy", "indexed"] if pair % 2 else ["indexed", "legacy"]
            row = dict(
                chapters=count,
                script_bytes=(work / "script.json").stat().st_size,
                first=first,
                task=task,
                pair=pair,
                order=order,
            )
            for mode in order:
                if mode == "legacy" and index.exists():
                    index.rename(hidden)
                elif mode == "indexed" and hidden.exists():
                    hidden.rename(index)
                if mode == "indexed":
                    assert isinstance(read_script(work)["chapters"], IndexedChapters)
                else:
                    assert not index.exists()
                write_cast(work / "cast.yaml", cast)
                cmd = [sys.executable, __file__, "--child", str(work), task, str(count), str(first)]
                row[mode] = json.loads(subprocess.check_output(cmd))
                if task == "export":
                    with TemporaryDirectory(dir=root) as retired:
                        for path in [root / "export", *(set(work.iterdir()) - inputs)]:
                            shutil.move(path, retired)
            assert row["legacy"]["summary"] == row["indexed"]["summary"]
            print(json.dumps(row), file=output, flush=True)


if __name__ == "__main__":
    if sys.argv[1:2] == ["--child"]:
        work, task, count, first = sys.argv[2:]
        print(json.dumps(measure(Path(work), task, int(count), int(first))))
    else:
        parser = argparse.ArgumentParser(description=__doc__)
        parser.add_argument("--out", type=Path, required=True)
        parser.add_argument("--smoke", action="store_true")
        args = parser.parse_args()
        with args.out.open("x", encoding="utf-8") as output:
            for count in [100] if args.smoke else [100, 2000]:
                with TemporaryDirectory() as root:
                    benchmark(Path(root), count, 1 if args.smoke else 5, output)
