"""From scribe run uv run --no-sync python dev/bench_p15.py.

Five alternating pairs, one encode per codec per pair shared by both source
policies. Measure encode without its probe, then the probe, write_bundle
(includes mandatory validation), explicit validation and stored ZIP creation.
Exclude synthesis, fixture generation, archive checks and listening samples.
"""

import argparse
import hashlib
import json
import platform
import random
import subprocess
import sys
import wave
from datetime import datetime
from io import BytesIO
from pathlib import Path
from time import perf_counter
from zipfile import ZipFile, ZipInfo

import numpy as np
from ebooklib import epub

SCRIBE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIBE))

from audio import encode  # noqa: E402
from bundle.models import Block, ChapterFile, Sentence  # noqa: E402
from bundle.validate import probe_audio_ffprobe, validate_bundle  # noqa: E402
from bundle.writer import write_bundle  # noqa: E402
from draft import book_id_for_file  # noqa: E402
from tts.kokoro import KokoroEngine, resolve_model_paths  # noqa: E402

RATE = 24000
SECONDS = 1800
MARKERS = [*range(0, SECONDS, 60), 1794]
VOICES = {"narrator": "af_heart", "James": "am_michael"}
LINES = [
    ("narrator", "The last ferry left the pier just after sunset."),
    ("James", "Did you see the silver flash beneath the bridge?"),
    ("narrator", "James shook the rain from his coat and listened."),
    ("James", "Six short whistles, then a pause, then three more."),
    ("narrator", "Something scratched against the bottom of the little boat."),
    ("James", "Keep the lantern steady while I check the ropes."),
    ("narrator", "A small black seal blinked up at him from the waves."),
    ("James", "So you're the one who stole my fish this morning!"),
    ("narrator", "The seal slipped away and the water slowly settled."),
    ("James", "Next time I'll bring an extra fish just for you."),
]


def fixture(models):
    engine = KokoroEngine(*resolve_model_paths(models))
    speech = [engine.synth(text, VOICES[name]) for name, text in LINES]
    pcm = np.zeros(SECONDS * RATE, dtype=np.float32)
    tone = 0.35 * np.sin(2 * np.pi * 1000 * np.arange(RATE // 10) / RATE)
    blocks = []
    for i, second in enumerate(range(0, SECONDS, 6)):
        line = i % len(LINES)
        speaker, text = LINES[line]
        samples = speech[line]
        assert 0.1 < np.max(np.abs(samples)) and len(samples) <= 5.45 * RATE, text
        start = second * RATE
        if second in MARKERS:
            pcm[start : start + len(tone)] = tone
        offset = start + RATE // 3
        pcm[offset : offset + len(samples)] = samples
        sentence = Sentence(
            i + 1, speaker, text, second * 1000, round((offset + len(samples)) * 1000 / RATE)
        )
        blocks.append(Block(i + 1, "para", sentences=[sentence]))
    return pcm, ChapterFile("1.1", 1, "The ferry", SECONDS * 1000, blocks), engine.engine_version


def make_book(path, chapter):
    book = epub.EpubBook()
    book.set_identifier("p15-ferry")
    book.set_title("P15 The ferry")
    book.set_language("en")
    image = subprocess.check_output(
        [
            "ffmpeg",
            "-v",
            "error",
            "-f",
            "rawvideo",
            "-pix_fmt",
            "rgb24",
            "-s",
            "2048x2048",
            "-i",
            "pipe:0",
            "-frames:v",
            "1",
            "-c:v",
            "png",
            "-f",
            "image2pipe",
            "pipe:1",
        ],
        input=random.Random(15).randbytes(2048 * 2048 * 3),
    )
    book.add_item(epub.EpubItem("sea", "sea.png", "image/png", image))
    page = epub.EpubHtml(title=chapter.title, file_name="ferry.xhtml", lang="en")
    page.content = '<p><img src="sea.png" alt="Sea spray"/></p>' + "".join(
        f"<p>{sentence.text}</p>" for sentence in chapter.sentences_in_order()
    )
    book.add_item(page)
    book.toc = book.spine = [page]
    book.add_item(epub.EpubNcx())
    book.add_item(epub.EpubNav())
    raw = BytesIO()
    epub.write_epub(raw, book, {"mtime": datetime(2026, 1, 1)})
    with ZipFile(raw) as source, ZipFile(path, "w") as target:
        for name in source.namelist():
            target.writestr(ZipInfo(name), source.read(name))


def decode(path, seconds):
    data = subprocess.check_output(
        [
            "ffmpeg",
            "-v",
            "error",
            "-i",
            path,
            "-t",
            str(seconds),
            "-ac",
            "1",
            "-ar",
            str(RATE),
            "-f",
            "s16le",
            "pipe:1",
        ]
    )
    assert len(data) == seconds * RATE * 2
    return np.frombuffer(data, dtype="<i2")


def check_markers(audio):
    samples = decode(audio, SECONDS)
    offsets = []
    for second in MARKERS:
        start = second * RATE
        left = max(0, start - RATE // 6)
        window = samples[left : start + RATE // 5]
        hits = np.flatnonzero(np.abs(window.astype(float)) > 4000)
        onset = left + hits[0] - start
        assert abs(onset) <= RATE // 20
        assert abs(left + hits[-1] - start - RATE // 10) <= RATE // 20
        offsets.append(int(onset))
    return offsets


def listen(out, pcm):
    folder = out / "listening"
    folder.mkdir(exist_ok=True)
    audio = out / "listening-only.ogg"
    subprocess.run(
        [
            "ffmpeg",
            "-v",
            "error",
            "-y",
            "-f",
            "s16le",
            "-ac",
            "1",
            "-ar",
            str(RATE),
            "-i",
            "pipe:0",
            "-c:a",
            "libopus",
            "-b:a",
            "24k",
            "-vbr",
            "off",
            "-frame_duration",
            "20",
            audio,
        ],
        input=encode._float_to_int16_bytes(pcm[: 36 * RATE]),
        check=True,
    )
    paths = {"Opus 24": audio, "Opus 32": out / "chapter.ogg", "MP3 64": out / "chapter.mp3"}
    order = list(paths)
    random.SystemRandom().shuffle(order)
    key = dict(zip("ABC", order, strict=True))
    for label, codec in key.items():
        samples = decode(paths[codec], 36)[6 * RATE :]
        with wave.open(str(folder / f"{label}.wav"), "wb") as clip:
            clip.setparams((1, 2, RATE, len(samples), "NONE", ""))
            clip.writeframes(samples.tobytes())
    (folder / "key.json").write_text(json.dumps(key, indent=2), encoding="utf-8")


def publish(bundle, codec, omit, chapter, audio, source, identity):
    voices = {
        name: dict(engine="kokoro", voice=voice, speed=1.0, pitch=1.0)
        for name, voice in VOICES.items()
    }
    start = perf_counter()
    result = write_bundle(
        [chapter], [audio], source, bundle, voices=voices, codec=codec, omit_source=omit
    )
    written = perf_counter()
    validation = validate_bundle(bundle)
    verified = perf_counter()
    assert validation.ok, validation.errors
    archive = bundle.with_suffix(".zip")
    with ZipFile(archive, "w") as target:
        for path in sorted(bundle.rglob("*")):
            if path.is_file():
                target.write(path, path.relative_to(bundle).as_posix())
    staged = perf_counter()

    book_id, digest = identity
    version = "1.3" if omit or codec == "opus" else "1.1"
    with ZipFile(archive) as zipped:
        manifest = json.loads(zipped.read("manifest.json"))
        assert manifest["id"] == result.book_id == book_id
        assert manifest["spec_version"] == version
        assert manifest["voices"] == voices
        assert manifest["audio"]["format"] == codec
        (entry,) = manifest["chapters"]
        assert entry["index"] == 1 and entry["duration_ms"] == chapter.duration_ms
        assert zipped.read(entry["audio"]) == audio.read_bytes()
        expected = dict(chapter.to_dict(), spec_version=version)
        assert json.loads(zipped.read(entry["text"])) == expected
        if omit:
            assert manifest["source"] == dict(omitted=True, sha256=digest)
            assert not (bundle / "source").exists()
        else:
            assert manifest["source"] == dict(file="source/book.epub", sha256=digest)
            assert hashlib.sha256(zipped.read("source/book.epub")).hexdigest() == digest
    return dict(
        write_s=written - start,
        verify_s=verified - written,
        stage_s=staged - verified,
        zip_bytes=archive.stat().st_size,
    )


def measure(out, codec, pair, pcm, chapter, source, identity):
    audio = out / ("chapter" + encode.AUDIO_SUFFIX[codec])
    probe_s = 0

    def timed_probe(path):
        nonlocal probe_s
        start = perf_counter()
        result = probe_audio_ffprobe(path)
        probe_s = perf_counter() - start
        return result

    start = perf_counter()
    duration = encode.encode_chapter_pcm(
        pcm, audio, expected_duration_ms=chapter.duration_ms, probe_fn=timed_probe
    )
    elapsed = perf_counter() - start
    assert probe_s > 0 and abs(duration - chapter.duration_ms) <= 50
    row = dict(
        pair=pair,
        codec=codec,
        encode_s=elapsed - probe_s,
        probe_s=probe_s,
        duration_ms=duration,
        audio_bytes=audio.stat().st_size,
        audio_sha256=hashlib.sha256(audio.read_bytes()).hexdigest(),
    )
    for omit in [False, True] if pair % 2 else [True, False]:
        policy = "omitted" if omit else "included"
        row[policy] = publish(
            out / f"{codec}-{policy}", codec, omit, chapter, audio, source, identity
        )
    row["marker_offsets_samples_24k"] = check_markers(audio)
    return row


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=SCRIBE.parent / "logs/p15")
    parser.add_argument("--models", type=Path, default=SCRIBE / "models")
    args = parser.parse_args()
    out = args.out
    out.mkdir(parents=True, exist_ok=True)
    pcm, chapter, engine = fixture(args.models)
    source = out / "ferry.epub"
    make_book(source, chapter)
    identity = book_id_for_file(source)
    report = dict(
        host=platform.platform(),
        python=platform.python_version(),
        engine=engine,
        ffmpeg=subprocess.check_output(["ffmpeg", "-version"], text=True).splitlines()[0],
        book_id=identity[0],
        source_sha256=identity[1],
        source_bytes=source.stat().st_size,
        pcm_f32_sha256=hashlib.sha256(pcm).hexdigest(),
        marker_seconds=MARKERS,
        runs=[],
    )
    for pair in range(1, 6):
        for codec in ["mp3", "opus"] if pair % 2 else ["opus", "mp3"]:
            print(f"Pair {pair} {codec}", flush=True)
            report["runs"].append(measure(out, codec, pair, pcm, chapter, source, identity))
            (out / "host.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    listen(out, pcm)


if __name__ == "__main__":
    main()
