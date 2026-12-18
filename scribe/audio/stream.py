"""Two-pass Scribe assembly. Only speech samples go into the private float32 spool."""

from __future__ import annotations

import tempfile
from collections.abc import Callable, Iterator
from dataclasses import dataclass
from typing import BinaryIO

import numpy as np

from audio import assemble, native
from audio.assemble import SentenceTiming, ms_for_samples, samples_for_ms
from audio.narration import PROFILES
from bundle.models import ChapterFile, Sentence
from tts.base import SAMPLE_RATE

CHUNK_SAMPLES = 48_000


@dataclass
class _Segment:
    voice: str
    samples: int
    pause: int


@dataclass
class StreamChapter:
    spool: BinaryIO
    segments: list[_Segment]
    timings: list[SentenceTiming]
    voice_gains: dict[str, float]
    chapter_gain: float
    sample_count: int
    check_stop: Callable[[], None] | None
    sample_rate = SAMPLE_RATE

    @property
    def duration_ms(self) -> int:
        return ms_for_samples(self.sample_count)

    def close(self) -> None:
        self.spool.close()

    def pcm16_chunks(self) -> Iterator[bytes]:
        self.spool.seek(0)
        written = 0
        for segment in self.segments:
            gain = self.voice_gains[segment.voice]
            for start in range(0, segment.samples, CHUNK_SAMPLES):
                if self.check_stop:
                    self.check_stop()
                count = min(segment.samples - start, CHUNK_SAMPLES)
                data = self.spool.read(count * 4)
                if len(data) != count * 4:
                    raise OSError("Incomplete chapter audio spool")
                yield native.pcm16(np.frombuffer(data, dtype=np.float32), gain, self.chapter_gain)
                written += count
            for start in range(0, segment.pause, CHUNK_SAMPLES):
                count = min(segment.pause - start, CHUNK_SAMPLES)
                yield bytes(count * 2)
                written += count
        if written != self.sample_count or self.spool.read(1):
            raise ValueError("Chapter audio length disagrees with the timing plan")


def assemble_chapter(
    chapter: ChapterFile,
    synth_fn: Callable[[Sentence], np.ndarray],
    *,
    voice_of: Callable[[Sentence], str],
    gain_of: Callable[[Sentence], float],
    profile: str = "default",
    check_stop: Callable[[], None] | None = None,
) -> StreamChapter:
    pauses = PROFILES[profile] if profile != "default" else None
    segments: list[_Segment] = []
    timings: list[SentenceTiming] = []
    peaks: dict[str, float] = {}
    offset = 0
    spool = tempfile.TemporaryFile()
    try:
        for block in chapter.blocks or ():
            if block.type == "break":
                if segments:
                    pause = samples_for_ms(pauses.scene if pauses else assemble.PAUSE_BREAK_MS)
                    segments[-1].pause += pause
                    offset += pause
                continue
            if block.type not in ("heading", "para", "quote"):
                raise ValueError(f"unknown block type '{block.type}' (block {block.id}).")
            for pos, sentence in enumerate(block.sentences):
                if sentence.sid != len(timings) + 1:
                    raise ValueError(f"chapter {chapter.chapter}: sids out of order")
                audio = assemble.sentence_audio(chapter, sentence, synth_fn, gain_of)
                voice = voice_of(sentence)
                peaks[voice] = max(peaks.get(voice, 0.0), native.peak(audio))
                start = ms_for_samples(offset)
                offset += audio.size
                end = ms_for_samples(offset)
                if start >= end:
                    raise ValueError(f"chapter {chapter.chapter}: empty timing for {sentence.sid}")
                timings.append(SentenceTiming(sentence.sid, start, end))
                pause = samples_for_ms(assemble.sentence_pause_ms(block, pos, pauses))
                segments.append(_Segment(voice, audio.size, pause))
                offset += pause
                spool.write(memoryview(audio))
        if not segments:
            raise ValueError(f"chapter {chapter.chapter}: no audio assembled (no sentences).")
        gains = assemble.gains_for_peaks(peaks)
        # Round the voice multiply to float32 before computing the final chapter gain.
        peak = max(float(np.float32(p) * np.float32(gains[v])) for v, p in peaks.items())
        chapter_gain = assemble.PEAK_TARGET / peak if peak else 1.0
        spool.flush()
        return StreamChapter(spool, segments, timings, gains, chapter_gain, offset, check_stop)
    except BaseException:
        spool.close()
        raise
