"""Offline feasibility spike for word onsets in sentence-timed chapter audio."""

from __future__ import annotations

import argparse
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
    session: ort.InferenceSession, vocab: dict[str, int], audio: np.ndarray, text: str,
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
    return [
        {"start": word.start(), "end": word.end(), "onset_ms": int(frame) * FRAME_MS}
        for word, frame in zip(words, word_frames, strict=True)
    ], "aligned"


def decode_audio(path: Path) -> np.ndarray:
    result = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", str(path), "-ac", "1", "-ar", str(SAMPLE_RATE),
         "-f", "f32le", "pipe:1"],
        check=True, stdout=subprocess.PIPE,
    )
    return np.frombuffer(result.stdout, dtype="<f4")


def align_chapter(model_dir: Path, chapter_path: Path, audio_path: Path) -> dict:
    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    load_start = time.perf_counter()
    session = ort.InferenceSession(
        str(model_dir / "model.onnx"), options, providers=["CPUExecutionProvider"],
    )
    load_seconds = time.perf_counter() - load_start
    vocab = json.loads((model_dir / "vocab.json").read_text(encoding="utf-8"))
    chapter = ChapterFile.from_dict(json.loads(chapter_path.read_text(encoding="utf-8")))
    started = time.perf_counter()
    audio = decode_audio(audio_path)
    rows = []
    for block in chapter.blocks or []:
        for sentence in block.sentences:
            start = sentence.start_ms
            end = sentence.end_ms
            if start is None or end is None:
                raise ValueError("A rendered chapter with sentence timings is required")
            samples = audio[start * SAMPLES_PER_MS:end * SAMPLES_PER_MS]
            ranges, status = align_sentence(session, vocab, samples, sentence.text)
            for word in ranges:
                word["onset_ms"] += start
            rows.append({"sid": sentence.sid, "status": status, "words": ranges})
    return {
        "chapter": chapter.chapter,
        "load_seconds": round(load_seconds, 3),
        "analysis_seconds": round(time.perf_counter() - started, 3),
        "decoded_ms": round(len(audio) * 1000 / SAMPLE_RATE),
        "sentences": rows,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("model_dir", type=Path)
    parser.add_argument("chapter", type=Path)
    parser.add_argument("audio", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    report = align_chapter(args.model_dir, args.chapter, args.audio)
    args.output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
