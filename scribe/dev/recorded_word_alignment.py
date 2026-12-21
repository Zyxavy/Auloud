"""Offline feasibility spike for word onsets in sentence-timed chapter audio."""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
import re
import subprocess
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort

from bundle.models import ChapterFile

SAMPLE_RATE = 16_000
SAMPLES_PER_MS = SAMPLE_RATE // 1000
FRAME_MS = 20  # Pinned Wav2Vec2 base feature extractor has a 320-sample stride.
WORDS = re.compile(r"[^\W_]+(?:['’][^\W\d_]+)*")
TITLES = {"MR": "MISTER", "MRS": "MISSUS", "DR": "DOCTOR"}


def align_sentence(
    session: ort.InferenceSession,
    vocab: dict[str, int],
    audio: np.ndarray,
    text: str,
) -> tuple[list[dict], str]:
    """Return timings only when the independent greedy transcript supports them."""
    words = list(WORDS.finditer(text))
    spoken_words = []
    for word in words:
        token = word.group().upper().replace("’", "'")
        if word.end() < len(text) and text[word.end()] == ".":
            token = TITLES.get(token, token)
        spoken_words.append(token)
    if not words or any(char not in vocab for char in "".join(spoken_words)):
        return [], "unsupported transcript"
    if len(audio) < 400 or (scale := audio.std()) < 1e-6:
        return [], "no speech window"

    expected = "|".join(spoken_words)
    normalized = ((audio - audio.mean()) / scale)[None, :]
    logits = session.run(["logits"], {"input_values": normalized})[0][0]
    best = logits.argmax(axis=1)
    frames = np.flatnonzero(np.r_[True, best[1:] != best[:-1]])
    frames = frames[best[frames] != vocab["<pad>"]]
    inverse = {index: char for char, index in vocab.items()}
    heard = "".join(inverse[index] for index in best[frames])
    if heard.strip("|") != expected:
        return [], f"transcript mismatch: {heard.strip('|').replace('|', ' ')}"

    first = len(heard) - len(heard.lstrip("|"))
    word_frames = [
        frames[first + i] for i in range(len(expected)) if i == 0 or expected[i - 1] == "|"
    ]
    ranges = []
    offset = previous = 0
    for word, frame in zip(words, word_frames, strict=True):
        offset += len(text[previous : word.start()].encode("utf-16-le")) // 2
        end = offset + len(word.group().encode("utf-16-le")) // 2
        ranges.append({"start": offset, "end": end, "onset_ms": int(frame) * FRAME_MS})
        offset, previous = end, word.end()
    return ranges, "aligned"


def fingerprint(path: Path) -> str:
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def score_references(report: dict, chapter: ChapterFile, reference: Path) -> dict:
    sentences = {s.sid: s for block in chapter.blocks or [] for s in block.sentences}
    predictions = {row["sid"]: row["words"] for row in report["sentences"]}
    errors = []
    skipped = 0
    with reference.open(encoding="utf-8-sig", newline="") as source:
        for row in csv.DictReader(source):
            if int(row["chapter"]) != chapter.chapter:
                continue
            sid, index = int(row["sid"]), int(row["word_index"])
            sentence = sentences[sid]
            tokens = WORDS.findall(sentence.text)
            if not 0 <= index < len(tokens) or tokens[index] != row["word"]:
                raise ValueError(f"Reference does not match sentence {sid}, word {index}")
            if not predictions[sid]:
                skipped += 1
                continue
            onset = predictions[sid][index]["onset_ms"] - sentence.start_ms
            errors.append(onset - int(row["onset_ms"]))
    if not errors and not skipped:
        raise ValueError("No references for this chapter")
    return {"signed_errors_ms": errors, "skipped": skipped}


def decode_audio(path: Path) -> np.ndarray:
    result = subprocess.run(
        [
            "ffmpeg",
            "-v",
            "error",
            "-i",
            str(path),
            "-ac",
            "1",
            "-ar",
            str(SAMPLE_RATE),
            "-f",
            "f32le",
            "pipe:1",
        ],
        check=True,
        stdout=subprocess.PIPE,
    )
    return np.frombuffer(result.stdout, dtype="<f4")


def align_chapter(model_dir: Path, chapter_path: Path, audio_path: Path) -> dict:
    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    load_start = time.perf_counter()
    session = ort.InferenceSession(
        str(model_dir / "model.onnx"),
        options,
        providers=["CPUExecutionProvider"],
    )
    load_seconds = time.perf_counter() - load_start
    vocab = json.loads((model_dir / "vocab.json").read_text(encoding="utf-8"))
    raw = chapter_path.read_bytes()
    chapter = ChapterFile.from_dict(json.loads(raw))
    audio_hash = fingerprint(audio_path)
    started = time.perf_counter()
    audio = decode_audio(audio_path)
    rows = []
    for block in chapter.blocks or []:
        for sentence in block.sentences:
            start = sentence.start_ms
            end = sentence.end_ms
            if start is None or end is None:
                raise ValueError("A rendered chapter with sentence timings is required")
            if start < 0 or end <= start:
                raise ValueError(f"Invalid sentence window for {sentence.sid}")
            samples = audio[start * SAMPLES_PER_MS : end * SAMPLES_PER_MS]
            ranges, status = align_sentence(session, vocab, samples, sentence.text)
            for word in ranges:
                word["onset_ms"] += start
            if ranges and ranges[-1]["onset_ms"] >= end:
                ranges, status = [], "outside sentence"
            rows.append({"sid": sentence.sid, "status": status, "words": ranges})
    if audio_hash != fingerprint(audio_path) or raw != chapter_path.read_bytes():
        raise ValueError("Chapter changed during alignment")
    return {
        "schema": 1,
        "offset_unit": "utf16",
        "audio_sha256": audio_hash,
        "chapter_sha256": hashlib.sha256(raw).hexdigest(),
        "chapter": chapter.chapter,
        "load_seconds": round(load_seconds, 3),
        "analysis_seconds": round(time.perf_counter() - started, 3),
        "decoded_ms": round(len(audio) * 1000 / SAMPLE_RATE),
        "sentences": rows,
    }


def player_file(report: dict) -> dict:
    result = {
        key: report[key]
        for key in (
            "schema",
            "offset_unit",
            "chapter",
            "chapter_sha256",
            "audio_sha256",
        )
    }
    result["sentences"] = [
        {
            "sid": row["sid"],
            "status": "aligned" if row["words"] else "fallback",
            "words": row["words"],
        }
        for row in report["sentences"]
    ]
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("model_dir", type=Path)
    parser.add_argument("chapter", type=Path)
    parser.add_argument("audio", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--reference", type=Path, help="Sentence-relative word onsets in CSV")
    parser.add_argument("--player-file", type=Path, help="Separate timing JSON to import in Player")
    args = parser.parse_args()
    inputs = {
        p.resolve()
        for p in (
            args.chapter,
            args.audio,
            args.reference,
            args.model_dir / "model.onnx",
            args.model_dir / "vocab.json",
        )
        if p
    }
    outputs = [p.resolve() for p in (args.output, args.player_file) if p]
    if inputs.intersection(outputs) or len(set(outputs)) != len(outputs):
        parser.error("Choose separate files for each input and output")
    report = align_chapter(args.model_dir, args.chapter, args.audio)
    if args.reference:
        chapter = ChapterFile.from_dict(json.loads(args.chapter.read_bytes()))
        report["reference"] = score_references(report, chapter, args.reference)
    args.output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    if args.player_file:
        payload = json.dumps(player_file(report), separators=(",", ":")).encode()
        if len(payload) > 4 * 1024 * 1024 or not any(row["words"] for row in report["sentences"]):
            parser.error("No usable Player file. Check the report for coverage and chapter size.")
        args.player_file.write_bytes(payload)


if __name__ == "__main__":
    main()
