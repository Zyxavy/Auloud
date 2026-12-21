"""P11. Run with Scribe's Python, the baseline scribe/ directory and an output directory."""

import ctypes
import hashlib
import json
import shutil
import subprocess
import sys
import tempfile
import time
from pathlib import Path

from ebooklib import epub

SCRIBE = Path(__file__).resolve().parents[1]
BOOKS, SENTENCES, CACHE_FILES = 10, 2000, 128


def write_book(path, identifier, title, chapters):
    book = epub.EpubBook()
    book.set_identifier(identifier)
    book.set_title(title)
    book.set_language("en")
    book.add_author("Auloud Benchmark")
    book.spine = []
    book.toc = []
    for i, (heading, body) in enumerate(chapters):
        name = f"ch{i + 1}.xhtml"
        chapter = epub.EpubHtml(title=heading, file_name=name, lang="en")
        chapter.content = f"<h1>{heading}</h1>{body}"
        book.add_item(chapter)
        book.spine.append(chapter)
        book.toc.append(epub.Link(name, heading, "one" if len(chapters) == 1 else f"id{i}"))
    book.add_item(epub.EpubNcx())
    book.add_item(epub.EpubNav())
    epub.write_epub(str(path), book)


def dialogue(n):
    names = ["Ana", "Marcus", "Beatrice", "Simon"]
    return (
        f"<p>At the numbered station {n}, beneath a weathered green sign, "
        "the train bell rang once. "
        f'"We should leave before sunrise," {names[n % 4]} said. '
        f"{names[(n + 1) % 4]} studied the map marked route {n} and answered, "
        f'"I will meet you beside marker {n} after the rain." '
        f"A blue lantern numbered {n} flickered beside the door.</p>"
    )


def draft(source, root, repeat):
    import text.nlp as nlp

    model = nlp.load_model()
    counts = {"call": 0, "pipe": 0, "texts": 0}

    class CountedModel:
        def __call__(self, text, *args, **kwargs):
            counts["call"] += 1
            counts["texts"] += 1
            return model(text, *args, **kwargs)

        def pipe(self, texts, *args, **kwargs):
            texts = list(texts)
            counts["pipe"] += 1
            counts["texts"] += len(texts)
            return model.pipe(texts, *args, **kwargs)

        def __getattr__(self, name):
            return getattr(model, name)

    nlp.load_model = CountedModel
    from draft import run_draft

    start = time.perf_counter()
    result = run_draft(source, work_root=root / ".scribe")
    elapsed = time.perf_counter() - start
    paths = result.script_path, result.cast_path, result.report_path, result.cast_report_path
    files = {p.name: p.read_bytes() for p in paths}
    script = json.dumps(
        json.loads(files["script.json"]), ensure_ascii=False, sort_keys=True, separators=(",", ":")
    )
    identical = None
    # Pair 1 counters include both drafts. Only the first draft is timed.
    if repeat:
        run_draft(source, work_root=root / ".scribe")
        identical = all(p.read_bytes() == files[p.name] for p in paths)
    return {
        "seconds": elapsed,
        "counts": counts,
        "chapters": len(result.chapters),
        "sentences": result.total_sentences,
        "words": result.total_words,
        "files": {name: hashlib.sha256(data).hexdigest() for name, data in files.items()},
        "script_semantic_sha256": hashlib.sha256(script.encode()).hexdigest(),
        "repeat_identical": identical,
    }


def host_cpu():
    if sys.platform != "win32":
        return None

    def sample():
        idle, kernel, user = ctypes.c_uint64(), ctypes.c_uint64(), ctypes.c_uint64()
        if not ctypes.windll.kernel32.GetSystemTimes(
            ctypes.byref(idle), ctypes.byref(kernel), ctypes.byref(user)
        ):
            raise ctypes.WinError()
        return idle.value, kernel.value + user.value

    idle, total = sample()
    time.sleep(0.2)
    end_idle, end_total = sample()
    if end_total > total:
        return round(100 * (1 - (end_idle - idle) / (end_total - total)), 1)


def child(code, task, *args):
    command = [sys.executable, __file__, "--child", code, task, *args]
    return json.loads(subprocess.check_output(command, text=True))


def draft_pairs(revisions, out, tmp):
    source = tmp / "unique-dialogue.epub"
    chapters = [
        (f"Chapter {i + 1}", "".join(dialogue(i * 20 + n) for n in range(20))) for i in range(3)
    ]
    write_book(source, "p11-unique-context", "P11 Unique Dialogue Context", chapters)
    with (out / "paired-draft.jsonl").open("w", encoding="utf-8") as log:
        for pair in range(1, 6):
            order = list(revisions)[:: 1 if pair % 2 else -1]
            results = {}
            for label in order:
                before = host_cpu()
                root = tmp / f"{pair}-{label}"
                root.mkdir()
                result = child(revisions[label], "draft", source, root, str(pair))
                results[label] = result
                record = {
                    "pair": pair,
                    "revision": label,
                    "order": order,
                    "exit_code": 0,
                    "result": result,
                    "host_cpu_pct_before": before,
                    "host_cpu_pct_after": host_cpu(),
                }
                print(json.dumps(record), file=log, flush=True)
                if not result["counts"]["texts"] or result["repeat_identical"] is False:
                    raise SystemExit(f"Draft work or repeat failed on pair {pair}, {label}")
            a, b = results["baseline"], results["final"]
            fields = ("chapters", "sentences", "words", "script_semantic_sha256")
            reports = ("cast.yaml", "draft_report.md", "cast_report.md")
            if any(a[k] != b[k] for k in fields) or any(
                a["files"][name] != b["files"][name] for name in reports
            ):
                raise SystemExit(f"Draft parity failed on pair {pair}")


def save(path, data):
    path.write_text(json.dumps(data), encoding="utf-8")


def library_seed(seed):
    from bundle.validate import probe_audio_ffprobe
    from draft import book_id_for_file
    from text.attribution import ATTRIBUTION_RULES_VERSION

    seed.mkdir()
    tone = seed / "tone.mp3"
    subprocess.run(
        [
            "ffmpeg",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:duration=2",
            "-ac",
            "1",
            "-ar",
            "24000",
            "-b:a",
            "64k",
            "-codec:a",
            "libmp3lame",
            tone,
        ],
        check=True,
    )
    duration = probe_audio_ffprobe(tone).duration_ms or 2000
    heading = "Chapter One"
    sentence = {
        "sid": 1,
        "speaker": "narrator",
        "start_ms": 0,
        "end_ms": duration,
        "text": "Synthetic benchmark sentence.",
    }
    for n in range(BOOKS):
        title = f"P11 Library Book {n:02d}"
        source = seed / f"book-{n:02d}.epub"
        write_book(
            source, title, title, [(heading, "<p>Synthetic words for a valid rendered bundle.</p>")]
        )
        book_id, sha = book_id_for_file(source)
        work = seed / ".scribe" / book_id
        cache = work / "tts-cache"
        cache.mkdir(parents=True)
        info = {"title": title, "author": "Auloud Benchmark"}
        script = work / "script.json"
        sentences = [dict(sentence, sid=i + 1, end_ms=1) for i in range(SENTENCES)]
        save(
            script,
            {
                **info,
                "source_file": source.name,
                "source_sha256": sha,
                "chapters": [
                    {
                        "chapter": 1,
                        "title": heading,
                        "blocks": [{"type": "para", "sentences": sentences}],
                    }
                ],
            },
        )
        stat = script.stat()
        save(
            work / "draft_meta.json",
            {
                "book_id": book_id,
                "script_size": stat.st_size,
                "script_mtime_ns": stat.st_mtime_ns,
                "attribution_rules_version": ATTRIBUTION_RULES_VERSION,
                **info,
                "source_sha256": sha,
                "chapter_count": 1,
                "total_sentences": SENTENCES,
            },
        )
        for i in range(CACHE_FILES):
            (cache / f"{i:04}.wav").write_bytes(bytes([i]) * 8192)
        bundle = seed / "bundles" / book_id
        for folder in ("source", "audio", "text"):
            (bundle / folder).mkdir(parents=True)
        shutil.copy2(source, bundle / "source/book.epub")
        shutil.copy2(tone, bundle / "audio/ch001.mp3")
        save(
            bundle / "text/ch001.json",
            {
                "spec_version": "1.1",
                "chapter": 1,
                "title": heading,
                "duration_ms": duration,
                "blocks": [{"id": 1, "type": "para", "sentences": [sentence]}],
            },
        )
        save(
            bundle / "manifest.json",
            {
                "spec_version": "1.1",
                "id": book_id,
                **info,
                "language": "en",
                "type": "epub",
                "source": {"file": "source/book.epub", "sha256": sha},
                "audio": {
                    "format": "mp3",
                    "channels": 1,
                    "sample_rate": 24000,
                    "bitrate_kbps": 64,
                    "cbr": True,
                },
                "voices": {
                    "narrator": {"engine": "test", "voice": "test", "speed": 1.0, "pitch": 1.0}
                },
                "chapters": [
                    {
                        "index": 1,
                        "title": heading,
                        "audio": "audio/ch001.mp3",
                        "text": "text/ch001.json",
                        "duration_ms": duration,
                    }
                ],
                "generator": "p11",
            },
        )


def scan(code, root):
    # Both sides prime with the current validator. Only the scan module varies.
    sys.path.insert(0, str(SCRIBE))
    from bundle.verdict import validate_and_record

    sys.path[0] = code
    import ui.books as books
    from bundle.validate import probe_audio_ffprobe

    counts = {"probes": 0, "script_reads": 0}
    read = books._read_json_file

    def probe(path):
        counts["probes"] += 1
        return probe_audio_ffprobe(path)

    def counted_read(path):
        if Path(path).name == "script.json":
            counts["script_reads"] += 1
        return read(path)

    bundles = sorted(p for p in (root / "bundles").iterdir() if p.is_dir())
    if len(bundles) != BOOKS or not all(validate_and_record(p, probe=probe).ok for p in bundles):
        raise SystemExit("Workspace priming failed")
    prime = counts["probes"]
    counts["probes"] = 0
    books._read_json_file = counted_read
    scan_books = books.scan_books
    start = time.perf_counter()
    first = scan_books(root, probe=probe)
    cold = time.perf_counter() - start
    cold_counts = counts.copy()
    start = time.perf_counter()
    second = scan_books(root, probe=probe)
    warm = time.perf_counter() - start

    def signature(rows):
        keys = ("id", "title", "chapters", "sentences", "bundles", "valid")
        return sorted(tuple(row[k] for k in keys) for row in rows)

    return {
        "cold_seconds": cold,
        "warm_seconds": warm,
        "prime_probe_count": prime,
        "cold_counts": cold_counts,
        "warm_counts": {k: counts[k] - cold_counts[k] for k in counts},
        "books": len(first),
        "valid_books": sum(bool(b["valid"]) for b in first),
        "signature": signature(first),
        "repeat_signature_equal": signature(first) == signature(second),
    }


def library_pairs(revisions, out, tmp):
    seed = tmp / "seed"
    library_seed(seed)
    records = []
    for pair in range(1, 6):
        order = list(revisions)[:: 1 if pair % 2 else -1]
        results = {}
        with tempfile.TemporaryDirectory(prefix="p11-library-") as folder:
            for label in order:
                root = shutil.copytree(seed, Path(folder) / label)
                result = child(revisions[label], "scan", root)
                results[label] = result
                if (
                    result["books"] != BOOKS
                    or result["valid_books"] != BOOKS
                    or not result["repeat_signature_equal"]
                ):
                    raise SystemExit(f"Library status failed on pair {pair}, {label}")
        a, b = results["baseline"], results["final"]
        if not a["cold_counts"]["probes"] or any(b["cold_counts"].values()):
            raise SystemExit(f"Unexpected scan work on pair {pair}: {results}")
        if a["signature"] != b["signature"]:
            raise SystemExit(f"Library parity failed on pair {pair}")
        records.append({"pair": pair, "order": order, **results})
        save(
            out / "library-pairs.json",
            {
                "books": BOOKS,
                "script_sentences_per_book": SENTENCES,
                "cache_files_per_book": CACHE_FILES,
                "cache_bytes_per_book": CACHE_FILES * 8192,
                "rendered_bundle_chapters_per_book": 1,
                "records": records,
            },
        )


def main():
    if sys.argv[1:2] == ["--child"]:
        code, task, *args = sys.argv[2:]
        if task == "draft":
            sys.path.insert(0, code)
            result = draft(Path(args[0]), Path(args[1]), args[2] == "1")
        else:
            result = scan(code, Path(args[0]))
        print(json.dumps(result))
        return

    if len(sys.argv) != 3:
        raise SystemExit("Usage: bench_p11.py BASELINE_SCRIBE_DIR OUTPUT_DIR")
    baseline, out = map(Path, sys.argv[1:])
    if not (baseline / "draft.py").is_file() or baseline.resolve() == SCRIBE:
        raise SystemExit("Expected a separate baseline scribe directory")
    sys.path.insert(0, str(SCRIBE))
    revisions = {"baseline": baseline.resolve(), "final": SCRIBE}
    out.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="p11-") as folder:
        draft_pairs(revisions, out, Path(folder))
        library_pairs(revisions, out, Path(folder))


if __name__ == "__main__":
    main()
