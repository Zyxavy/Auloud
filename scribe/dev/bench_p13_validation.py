"""From scribe run uv run python dev/bench_p13_validation.py --out FILE.

--smoke runs the archived baseline once per size. Otherwise discard one
warmup pair per size and record five alternating pairs. Cold and warm refer
to the render workspace. Each side starts a fresh interpreter for builds
and another for explicit validation. Times exclude interpreter startup,
imports, fixture creation and output comparisons. Probe seconds are summed
subprocess latencies, which can overlap other work during export.
"""

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
from datetime import datetime
from pathlib import Path
from tempfile import TemporaryDirectory
from time import perf_counter
from unittest.mock import patch
from zipfile import ZipFile, ZipInfo

SCRIBE = Path(__file__).resolve().parents[1]
BASE = "9f7ce19"


def fixture(book, count):
    from ebooklib import epub

    volume = epub.EpubBook()
    volume.set_identifier(f"p13-{count}")
    volume.set_title("River walks")
    volume.set_language("en")
    chapters = []
    for index in range(1, count + 1):
        title = f"Walk {index}"
        item = epub.EpubHtml(title=title, file_name=f"walk{index}.xhtml", lang="en")
        # Stay above the tiny-chapter merge threshold.
        body = " ".join(
            f"On day {day} of walk {index} the quiet fox crossed the mossy hill at dawn "
            "and followed the river to the old mill."
            for day in range(1, 11)
        )
        item.content = f"<h1>{title}</h1><p>{body}</p>"
        volume.add_item(item)
        chapters.append(item)
    volume.toc = volume.spine = chapters
    volume.add_item(epub.EpubNcx())
    volume.add_item(epub.EpubNav())
    raw = book.with_suffix(".zip")
    epub.write_epub(str(raw), volume, {"mtime": datetime(2026, 1, 1)})
    with ZipFile(raw) as source, ZipFile(book, "w") as target:
        for name in source.namelist():
            target.writestr(ZipInfo(name), source.read(name))


def make_m4a(mp3, dest):
    """Scribe exports MP3 only. Prepare one shared device-style validation input."""
    shutil.copytree(mp3, dest, ignore=shutil.ignore_patterns("*.mp3"))
    path = dest / "manifest.json"
    manifest = json.loads(path.read_bytes())
    manifest.update(spec_version="2.0", render_state="complete")
    manifest["audio"]["format"] = "m4a"
    manifest["voices"]["dialogue"] = manifest["voices"]["narrator"]
    for chapter in manifest["chapters"]:
        source = mp3 / chapter["audio"]
        chapter["audio"] = source.relative_to(mp3).with_suffix(".m4a").as_posix()
        subprocess.run(
            [
                "ffmpeg",
                "-v",
                "error",
                "-i",
                source,
                "-c:a",
                "aac",
                "-b:a",
                "64k",
                dest / chapter["audio"],
            ],
            check=True,
        )
        text = dest / chapter["text"]
        data = json.loads(text.read_bytes())
        data["spec_version"] = "2.0"
        text.write_text(json.dumps(data), encoding="utf-8")
    path.write_text(json.dumps(manifest), encoding="utf-8")


def fingerprint(bundle, count):
    chapters = json.loads((bundle / "manifest.json").read_bytes())["chapters"]
    assert len(chapters) == count
    hashes = {}
    for key in ("text", "audio"):
        digest = hashlib.sha256()
        for chapter in chapters:
            digest.update(hashlib.sha256((bundle / chapter[key]).read_bytes()).digest())
        hashes[key] = digest.hexdigest()
    return dict(hashes, chapters=len(chapters), audio_ms=sum(c["duration_ms"] for c in chapters))


def measure(operation, *args, **kwargs):
    run = subprocess.run
    probes = []

    def timed(command, *a, **kw):
        if Path(command[0]).stem.lower() != "ffprobe":
            return run(command, *a, **kw)
        frame = sys._getframe(1)
        while frame and frame.f_code.co_name not in (
            "_encode_chunks",
            "chapter_up_to_date",
            "validate_bundle",
        ):
            frame = frame.f_back
        origin = frame.f_code.co_name if frame else "other"
        start = perf_counter()
        result = run(command, *a, **kw)
        probes.append((origin, perf_counter() - start, result.returncode))
        return result

    with patch.object(subprocess, "run", timed):
        start = perf_counter()
        result = operation(*args, **kwargs)
        elapsed = perf_counter() - start
    origins = {}
    for origin, seconds, _ in probes:
        bucket = origins.setdefault(origin, {"calls": 0, "s": 0.0})
        bucket["calls"] += 1
        bucket["s"] += seconds
    return result, dict(
        wall_s=elapsed,
        probes=len(probes),
        probe_s=sum(p[1] for p in probes),
        probe_errors=sum(p[2] != 0 for p in probes),
        by_caller=origins,
    )


def exports(folder, count):
    import numpy as np

    from build import run_build
    from tts.base import TTSEngine

    class Engine(TTSEngine):
        engine_version = "p13-noise-1"
        sample_rate = 24_000
        calls = 0

        def synth(self, text, voice, speed):
            self.calls += 1
            seed = int.from_bytes(hashlib.sha256(text.encode()).digest()[:8])
            rng = np.random.default_rng(seed)
            ms = 808 if text.startswith("Walk") else 661
            return rng.integers(-8192, 8192, ms * 24).astype("f") / 32768.0

    rows = {}
    for phase in ("cold", "warm"):
        engine = Engine()
        result, row = measure(
            run_build,
            folder.parent / "book.epub",
            work_root=folder / "work",
            out_dir=folder / phase,
            engine=engine,
            workers=1,
            strict=True,
            show_progress=False,
        )
        assert not result.failed and not result.omitted_sentences
        expected = (count, 0) if phase == "cold" else (0, count)
        assert (result.rendered, result.skipped) == expected
        assert (engine.calls > 0) == (phase == "cold")
        row.update(
            rendered=result.rendered,
            skipped=result.skipped,
            synth=engine.calls,
            sentences=result.total_sentences,
            errors=len(result.failed),
        )
        rows[phase] = row
        output = fingerprint(folder / phase, count)
        if phase == "cold":
            rows["mp3"] = output
        else:
            assert output == rows["mp3"], "Unchanged export changed timed text or MP3"
    return rows


def validations(folder, count):
    from bundle.validate import validate_bundle

    rows = {}
    for fmt, bundle in (("mp3", folder / "warm"), ("m4a", folder.parent / "m4a")):
        verdict, row = measure(validate_bundle, bundle)
        row.update(ok=verdict.ok, errors=len(verdict.errors))
        if verdict.errors:
            print(verdict.errors[:3], file=sys.stderr)
        rows[f"validate_{fmt}"] = row
    rows["m4a"] = fingerprint(folder.parent / "m4a", count)
    return rows


def child(source, folder, count, task):
    subprocess.run(
        [sys.executable, "-I", __file__, "--child", source, folder, str(count), task],
        cwd=folder,
        check=True,
        stdout=sys.stderr,
    )
    return json.loads((folder / f"{task}.json").read_bytes())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--large", type=int, default=50)
    parser.add_argument("--smoke", action="store_true")
    args = parser.parse_args()
    if args.large < 50:
        parser.error("--large must be at least 50")
    with TemporaryDirectory() as tmp, args.out.open("x", encoding="utf-8") as log:
        root = Path(tmp)
        archive = root / "base.zip"
        subprocess.run(
            ["git", "archive", "--format=zip", "-o", archive, BASE, "scribe/"],
            cwd=SCRIBE.parent,
            check=True,
        )
        with ZipFile(archive) as source:
            source.extractall(root)
        sources = {BASE: root / "scribe", "candidate": SCRIBE}
        os.environ["SCRIBE_AUDIO_LIBRARY"] = str(root / "no-native-library")
        os.environ.pop("SCRIBE_RANGE_TRACE", None)
        for count in (1, args.large):
            case = root / str(count)
            case.mkdir()
            book = case / "book.epub"
            fixture(book, count)
            reference = {}
            for pair in [1] if args.smoke else range(6):
                order = [BASE] if args.smoke else list(sources)
                if pair and pair % 2 == 0:
                    order.reverse()
                for side in order:
                    record = dict(
                        pair=pair,
                        side=side,
                        chapters=count,
                        smoke=args.smoke,
                        epub=hashlib.sha256(book.read_bytes()).hexdigest(),
                    )
                    try:
                        with TemporaryDirectory(dir=case) as run:
                            folder = Path(run)
                            record.update(child(sources[side], folder, count, "exports"))
                            if not (case / "m4a").exists():
                                make_m4a(folder / "warm", case / "m4a")
                            record.update(child(sources[side], folder, count, "validations"))
                        for fmt in ("mp3", "m4a"):
                            assert reference.setdefault(fmt, record[fmt]) == record[fmt], fmt
                        for phase in ("cold", "warm", "validate_mp3", "validate_m4a"):
                            row = record[phase]
                            assert not row["errors"] and not row["probe_errors"], phase
                    except Exception as exc:
                        record["error"] = type(exc).__name__
                        raise
                    finally:
                        if pair or "error" in record:
                            print(json.dumps(record, separators=(",", ":")), file=log, flush=True)
                    print(f"{count} chapters, pair {pair}, {side}", flush=True)


if __name__ == "__main__":
    if not __debug__:
        sys.exit("Run without -O to enable output checks")
    if sys.argv[1:2] == ["--child"]:
        source, work, size, task = sys.argv[2:]
        sys.path.insert(0, source)
        operation = {"exports": exports, "validations": validations}[task]
        data = operation(Path(work), int(size))
        (Path(work) / f"{task}.json").write_text(json.dumps(data), encoding="utf-8")
    else:
        main()
