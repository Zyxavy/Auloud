"""A short draft passage for cast review."""

from __future__ import annotations

import io
import wave
from dataclasses import dataclass, replace
from pathlib import Path
from typing import Any

import numpy as np

from audio.assemble import PAUSE_SENTENCE_MS, apply_loudness_gain, assemble_chapter, samples_for_ms
from audio.narration import Narration
from build import VOICE_PITCH, narrator_entry_fallback, resolve_chapter
from bundle.models import ChapterFile, Sentence
from text.cast import ResolvedVoice
from tts.base import SAMPLE_RATE, TTSEngine
from tts.cache import get_or_synth

MAX_SCENE_SENTENCES = 8
MAX_SCENE_CHARS = 1200


def resolve_draft_chapter(
    cast: dict[str, Any],
    chapter: ChapterFile,
) -> dict[int, ResolvedVoice]:
    voice, speed, engine = narrator_entry_fallback(cast)
    return resolve_chapter(
        cast,
        chapter,
        narrator_voice=voice,
        narrator_speed=speed,
        narrator_engine=engine,
    )


@dataclass(frozen=True)
class Scene:
    chapter: ChapterFile
    voices: dict[int, ResolvedVoice]
    selected_quote: dict[str, int]

    def lines(self) -> list[dict[str, Any]]:
        return [
            {
                "text": sentence.text,
                "speaker": self.voices[sentence.sid].character,
                "selected": sentence.quote == self.selected_quote,
            }
            for sentence in self.chapter.sentences_in_order()
        ]


def select_scene(
    chapter: ChapterFile,
    cast: dict[str, Any],
    block: int,
    quote: int,
) -> Scene | None:
    key = {"chapter": chapter.chapter, "block": block, "quote": quote}
    sentences = chapter.sentences_in_order()
    matching = [
        i
        for i, sentence in enumerate(sentences)
        if sentence.kind == "dialogue" and sentence.quote == key
    ]
    if not matching:
        return None

    first = matching[0]
    start = max(0, first - 1)
    if sum(len(s.text) for s in sentences[start : first + 1]) > MAX_SCENE_CHARS:
        start = first
    end = min(len(sentences), matching[-1] + 2, start + MAX_SCENE_SENTENCES)
    return passage(chapter, cast, sentences[start:end], sentences[first].sid, key)


def passage(chapter, cast, sentences, required_sid, key=None) -> Scene:
    chosen: dict[int, Sentence] = {}
    chars = 0
    for sentence in sentences:
        chars += len(sentence.text)
        if chars > MAX_SCENE_CHARS:
            break
        chosen[sentence.sid] = replace(sentence, sid=len(chosen) + 1)
    if required_sid not in chosen:
        raise ValueError("The first sentence is too long to preview.")

    blocks = []
    for source in chapter.blocks or []:
        lines = [chosen[s.sid] for s in source.sentences if s.sid in chosen]
        if lines or (blocks and source.type == "break"):
            blocks.append(replace(source, sentences=lines))
    while blocks[-1].type == "break":
        blocks.pop()
    clip = replace(chapter, blocks=blocks)
    voices = resolve_draft_chapter(cast, chapter)
    return Scene(clip, {item.sid: voices[sid] for sid, item in chosen.items()}, key or {})


def load_preview_engine(name: str, models: Path) -> TTSEngine:
    if name == "kokoro":
        from tts.kokoro import DeferredKokoro, KokoroEngine, resolve_model_paths

        def load() -> TTSEngine:
            import onnxruntime
            from kokoro_onnx import Kokoro

            model, voices = resolve_model_paths(models)
            session = onnxruntime.InferenceSession(str(model), providers=["CPUExecutionProvider"])
            backend = Kokoro.from_session(session, str(voices))
            return KokoroEngine.from_session(backend, model, voices)

        return DeferredKokoro(models, load)
    if name == "piper":
        from tts.piper import PiperEngine

        return PiperEngine(models)
    raise ValueError(f"Unsupported preview engine: {name}.")


def render_wav(scene: Scene, models: Path, cache: Path, tuning: Narration | None = None) -> bytes:
    if tuning is None:
        tuning = Narration.load(cache.parent)
    engines = {
        name: load_preview_engine(name, models)
        for name in dict.fromkeys(voice.engine for voice in scene.voices.values())
    }

    def synth(sentence: Sentence) -> np.ndarray:
        voice = scene.voices[sentence.sid]
        pcm = get_or_synth(
            engines[voice.engine],
            tuning.spoken(sentence.text),
            voice.voice,
            voice.speed,
            VOICE_PITCH,
            cache,
        )
        return pcm if pcm.size else np.zeros(samples_for_ms(PAUSE_SENTENCE_MS), dtype=np.float32)

    def voice_of(sentence: Sentence) -> str:
        voice = scene.voices[sentence.sid]
        return f"{voice.engine}:{voice.voice}"

    assembled = assemble_chapter(
        scene.chapter,
        synth,
        voice_of=voice_of,
        profile=tuning.profile,
        gain_of=lambda sentence: scene.voices[sentence.sid].gain,
    )
    pcm = apply_loudness_gain(assembled.pcm)
    stream = io.BytesIO()
    with wave.open(stream, "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(SAMPLE_RATE)
        wav.writeframes((pcm.clip(-1, 1) * 32767).astype("<i2").tobytes())
    return stream.getvalue()
