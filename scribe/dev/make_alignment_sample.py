"""Render two small, original multi-voice chapters for the recorded timing spike."""

from __future__ import annotations

import argparse
import json
import subprocess
from itertools import groupby
from pathlib import Path

import numpy as np
import onnxruntime as ort
import soundfile as sf
from kokoro_onnx import Kokoro

from audio.assemble import assemble_chapter
from audio.encode import encode_assembled_chapter
from bundle.models import Block, ChapterFile, Sentence
from dev.recorded_word_alignment import WORDS
from tts.kokoro import LANG, resolve_model_paths

CHAPTERS = (
    (
        ("am_onyx", "Paper. Seven. Coffee. Zebra."),
        ("af_heart", "Warm, then cold. Safe, then lost."),
        ("am_onyx", "Mr. Green crossed the quiet bridge."),
        ("af_heart", "I won't leave until the rain stops."),
        ("am_onyx", "The clock struck 12, and the lights went out."),
        ("af_heart", "Wait! What was that?"),
    ),
    (
        ("af_heart", "Silver. Pocket. Thunder. Yellow."),
        ("am_onyx", "Go, go, go!"),
        ("af_heart", "Dr. Reed tapped twice on the door."),
        ("am_onyx", "The battered blue latch rattled against the empty frame."),
        ("af_heart", "Don't wait for me, she whispered."),
        ("am_onyx", "He heard nothing, then felt the floor begin to shake."),
    ),
)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("models", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    options = ort.SessionOptions()
    options.intra_op_num_threads = 4
    model, voices = resolve_model_paths(args.models)
    session = ort.InferenceSession(str(model), options, providers=["CPUExecutionProvider"])
    engine = Kokoro.from_session(session, str(voices))
    outputs = [output.name for output in session.get_outputs()]
    print(f"Installed Kokoro ONNX outputs: {outputs}")
    for index, lines in enumerate(CHAPTERS, 1):
        sentences = [Sentence(sid, voice, text) for sid, (voice, text) in enumerate(lines, 1)]
        blocks = [Block(s.sid, "para", sentences=[s]) for s in sentences]
        chapter = ChapterFile("2.0", index, f"Chapter {index}", blocks=blocks)
        word_timings = {}

        def synth(sentence: Sentence) -> np.ndarray:
            pcm, _, timings = engine.create_timed(sentence.text, sentence.speaker, lang=LANG)
            if sentence.sid == 1:
                plain, _ = engine.create(sentence.text, sentence.speaker, lang=LANG)
                print(f"Chapter {index}: {len(pcm)} timed, {len(plain)} plain first-line samples")
            starts = []
            for space, group in groupby(timings, lambda t: t.phoneme.isspace()):
                if not space:
                    first = next((t for t in group if t.phoneme.isalpha()), None)
                    if first is not None:
                        starts.append(first.start)
            words = list(WORDS.finditer(sentence.text))
            # Count agreement is enough to measure this fixed fixture. A renderer needs a
            # verified text-to-phoneme map before handling arbitrary expansions or compounds.
            word_timings[sentence.sid] = (
                [
                    {"start": word.start(), "end": word.end(), "onset_ms": round(seconds * 1000)}
                    for word, seconds in zip(words, starts)
                ]
                if len(words) == len(starts)
                else []
            )
            return pcm

        audio = assemble_chapter(
            chapter,
            synth,
            voice_of=lambda sentence: sentence.speaker,
        )
        chapter.duration_ms = audio.duration_ms
        for sentence, timing in zip(sentences, audio.timings, strict=True):
            sentence.start_ms = timing.start_ms
            sentence.end_ms = timing.end_ms
        prefix = f"ch{index:03}"
        wav = args.output / f"{prefix}.wav"
        sf.write(wav, audio.pcm, audio.sample_rate, subtype="FLOAT")
        encode_assembled_chapter(audio, args.output / f"{prefix}.mp3")
        subprocess.run(
            [
                "ffmpeg",
                "-v",
                "error",
                "-y",
                "-i",
                str(wav),
                "-c:a",
                "aac",
                "-b:a",
                "64k",
                str(args.output / f"{prefix}.m4a"),
            ],
            check=True,
        )
        (args.output / f"{prefix}.json").write_text(
            json.dumps(chapter.to_dict(), indent=2) + "\n",
            encoding="utf-8",
        )
        native_rows = []
        for sentence, timing in zip(sentences, audio.timings, strict=True):
            ranges = word_timings[sentence.sid]
            for word in ranges:
                word["onset_ms"] += timing.start_ms
            native_rows.append({"sid": sentence.sid, "words": ranges})
        (args.output / f"{prefix}.native.json").write_text(
            json.dumps({"chapter": index, "sentences": native_rows}, indent=2) + "\n",
            encoding="utf-8",
        )


if __name__ == "__main__":
    main()
