from contextlib import closing

import numpy as np
import pytest

from audio import assemble, native, stream
from audio.encode import _float_to_int16_bytes
from bundle.models import Block, ChapterFile, Sentence


def chapter():
    return ChapterFile(
        "2.0",
        1,
        "Voices",
        blocks=[
            Block(1, "break"),
            Block(2, "heading", sentences=[Sentence(1, "narrator", "One")]),
            Block(
                3,
                "para",
                sentences=[
                    Sentence(2, "dialogue", "Stop!", kind="dialogue", split_pair=1),
                    Sentence(3, "narrator", "she said.", split_pair=1),
                    Sentence(4, "dialogue", "Wait-", kind="dialogue"),
                ],
            ),
            Block(4, "break"),
            Block(5, "quote", sentences=[Sentence(5, "dialogue", "Go.", kind="dialogue")]),
            Block(6, "break"),
        ],
    )


def voice(sentence):
    return sentence.speaker


def gain(sentence):
    return 1.17 if sentence.sid == 3 else 0.81


@pytest.mark.parametrize("profile", ["default", "natural", "dramatic", "fast"])
@pytest.mark.parametrize("fallback", [False, True])
def test_stream_matches_reference(monkeypatch, profile, fallback):
    if fallback:
        monkeypatch.setattr(native, "_library", lambda: None)
    rng = np.random.default_rng(62)
    samples = [rng.uniform(-0.8, 0.8, n).astype("f") for n in (2412, 48001, 132, 48000, 72012)]
    samples[1].fill(0)
    calls = []

    def synth(sentence):
        calls.append(sentence.sid)
        return samples[sentence.sid - 1]

    options = dict(voice_of=voice, gain_of=gain, profile=profile)
    expected = assemble.assemble_chapter(chapter(), synth, **options)
    calls.clear()
    with closing(stream.assemble_chapter(chapter(), synth, **options)) as result:
        assert result.timings == expected.timings
        assert result.voice_gains == expected.voice_gains
        assert result.sample_count == expected.sample_count
        assert result.duration_ms == expected.duration_ms
        chunks = list(result.pcm16_chunks())
        assert all(len(chunk) <= 2 * stream.CHUNK_SAMPLES for chunk in chunks)
        assert b"".join(chunks) == _float_to_int16_bytes(assemble.apply_loudness_gain(expected.pcm))
        assert calls == [1, 2, 3, 4, 5]


def test_silent_chapter_and_truncated_spool():
    def silence(_):
        return np.zeros(2400, np.float32)

    with closing(
        stream.assemble_chapter(chapter(), silence, voice_of=voice, gain_of=gain)
    ) as result:
        assert result.voice_gains == {"narrator": 1.0, "dialogue": 1.0}
        assert b"".join(result.pcm16_chunks()) == bytes(result.sample_count * 2)
        result.spool.truncate(4)
        with pytest.raises(OSError, match="Incomplete"):
            list(result.pcm16_chunks())


def test_failed_first_pass_releases_spool(monkeypatch):
    spool = stream.tempfile.TemporaryFile()
    monkeypatch.setattr(stream.tempfile, "TemporaryFile", lambda: spool)
    with pytest.raises(ValueError, match="not finite"):
        stream.assemble_chapter(
            chapter(), lambda _: np.array([np.nan]), voice_of=voice, gain_of=gain
        )
    assert spool.closed
