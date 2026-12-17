"""Compare two concurrent chapter exports in a packaged Windows CPU helper."""

import argparse
import hashlib
import json
import os
import subprocess
import sys
import sysconfig
import tempfile
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent


def fixture(path):
    from ebooklib import epub

    book = epub.EpubBook()
    book.set_identifier("stream-benchmark")
    book.set_title("Two walks")
    book.set_language("en")
    chapters = []
    for title, count in (("Morning", 25), ("Evening", 180)):
        item = epub.EpubHtml(title=title, file_name=f"{title}.xhtml", lang="en")
        body = " ".join(
            f"On walk number {n} the quiet fox crosses the mossy hill at dawn."
            for n in range(count)
        )
        item.content = f"<h1>{title}</h1><p>{body}</p>"
        book.add_item(item)
        chapters.append(item)
    book.toc = chapters
    book.add_item(epub.EpubNcx())
    book.add_item(epub.EpubNav())
    book.spine = chapters
    epub.write_epub(str(path), book)


def worker(folder, mode):
    import numpy as np

    installed = Path(sysconfig.get_path("purelib")) / "scribe"
    sys.path.insert(0, str(installed))
    import audio

    if mode == "baseline":
        sys.path.insert(0, str(folder / "base"))
        audio.__path__.insert(0, str(folder / "base/audio"))
    else:
        from audio import native

        if not native.available():
            raise RuntimeError("Packaged audio library unavailable")

    from build import run_build
    from bundle.validate import validate_bundle

    from tts.base import TTSEngine

    class Engine(TTSEngine):
        sample_rate = 24_000
        engine_version = "tones-1"

        def synth(self, text, voice, speed):
            t = np.arange(72_000) / self.sample_rate
            tone = np.sin(2 * np.pi * (220 + len(text)) * t)
            return (np.rint(tone * 8192) / 32768).astype("f")

    os.environ["SCRIBE_RANGE_TRACE"] = str(folder)
    for cache in ("cold", "warm"):
        start = time.perf_counter()
        result = run_build(
            folder / "book.epub",
            work_root=folder / "work",
            out_dir=folder / cache,
            workers=2,
            engine=Engine(),
            show_progress=False,
            strict=True,
            force_chapters=[1, 2],
        )
        validation = validate_bundle(result.bundle_dir)
        end = time.perf_counter()
        if not validation.ok or result.rendered != 2 or result.omitted_sentences:
            raise RuntimeError(f"Incomplete export: {validation.errors}")
        if (cache == "warm") != (result.cache_misses == 0):
            raise RuntimeError("Unexpected cache activity")
        trace = (folder / f"{os.getpid()}.jsonl").read_text().splitlines()
        events = [e for e in map(json.loads, trace) if e["start"] >= start]
        ready = [e["start"] for e in events if e["name"] == "validated"]
        spans = [e for e in events if e["name"] == "assembly"]
        if (
            len(ready) != 2
            or len(spans) != 2
            or max(e["start"] for e in spans) >= min(e["end"] for e in spans)
        ):
            raise RuntimeError("Expected two overlapping assemblies and two validated chapters")
        hashes = {
            p.name: hashlib.sha256(p.read_bytes()).hexdigest()
            for p in sorted(result.bundle_dir.glob("*/ch*"))
            if p.suffix in (".mp3", ".json")
        }
        if len(hashes) != 4:
            raise RuntimeError("Missing chapter outputs")
        print(
            json.dumps(
                dict(
                    mode=mode,
                    cache=cache,
                    start=start,
                    end=end,
                    first_s=min(ready) - start,
                    total_s=end - start,
                    misses=result.cache_misses,
                    hits=result.cache_hits,
                    audio_ms=result.total_audio_ms,
                    hashes=hashes,
                )
            ),
            flush=True,
        )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("helper", type=Path)
    parser.add_argument("--pairs", type=int, default=5)
    parser.add_argument("--worker", choices=("baseline", "stream"))
    args = parser.parse_args()
    if args.worker:
        worker(args.helper, args.worker)
        return
    helper = args.helper.resolve()
    python = helper / "python/python.exe"
    env = dict(os.environ, PATH=str(helper / "ffmpeg") + os.pathsep + os.environ["PATH"])
    reference = None
    with tempfile.TemporaryDirectory() as root:
        folder = Path(root)
        fixture(folder / "book.epub")
        for pair in range(args.pairs):
            modes = ("baseline", "stream")
            for mode in reversed(modes) if pair % 2 else modes:
                trial = folder / f"{mode}-{pair}"
                trial.mkdir()
                (trial / "book.epub").write_bytes((folder / "book.epub").read_bytes())
                if mode == "baseline":
                    (trial / "base/audio").mkdir(parents=True)
                    for name in ("build.py", "audio/assemble.py", "audio/encode.py"):
                        (trial / "base" / name).write_bytes(
                            subprocess.check_output(
                                ["git", "show", f"acbe1df:scribe/{name}"], cwd=HERE
                            )
                        )
                samples = trial / "samples.csv"
                with subprocess.Popen(
                    [python, Path(__file__).resolve(), trial, "--worker", mode],
                    cwd=trial,
                    env=env,
                    stdout=subprocess.PIPE,
                    text=True,
                ) as proc:
                    sampler = subprocess.Popen(
                        [
                            "powershell.exe",
                            "-NoProfile",
                            "-ExecutionPolicy",
                            "Bypass",
                            "-File",
                            HERE / "sample-range.ps1",
                            str(proc.pid),
                            helper,
                            samples,
                        ]
                    )
                    output, _ = proc.communicate()
                    if sampler.wait(timeout=30) or proc.returncode:
                        raise RuntimeError("Export or sampling failed")
                records = [line.split(",") for line in samples.read_text().splitlines()]
                rows = [json.loads(line) for line in output.splitlines() if line.startswith("{")]
                if len(rows) != 2:
                    raise RuntimeError("Missing cold or warm result")
                for row in rows:
                    start, end = row.pop("start"), row.pop("end")
                    ram = [int(r[2]) for r in records if start <= int(r[0]) / int(r[1]) <= end]
                    row.update(peak_bytes=max(ram), samples=len(ram), pair=pair)
                    if reference is None:
                        reference = row["hashes"]
                    if row["hashes"] != reference:
                        raise RuntimeError("Timed text or encoded MP3 changed")
                    print(json.dumps(row), flush=True)


if __name__ == "__main__":
    main()
