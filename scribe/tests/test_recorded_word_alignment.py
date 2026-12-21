import json

import numpy as np
from dev.recorded_word_alignment import align_sentence, player_file


def test_repeated_words_keep_their_greedy_frames_with_outer_separators():
    class RepeatedWords:
        def run(self, _outputs, _inputs):
            token_ids = [3, 1, 1, 2, 3, 1, 2, 3, 0]
            return [np.eye(4)[[token_ids]]]

    audio = np.tile(np.array([-0.3, 0.3], dtype=np.float32), 250)
    ranges, status = align_sentence(
        RepeatedWords(),
        {"<pad>": 0, "G": 1, "O": 2, "|": 3},
        audio,
        "Go, go!",
    )
    assert status == "aligned"
    assert json.loads(json.dumps(ranges)) == [
        {"start": 0, "end": 2, "onset_ms": 20},
        {"start": 4, "end": 6, "onset_ms": 100},
    ]


def test_mismatched_audio_does_not_get_forced_word_timings():
    class WrongTranscript:
        def run(self, _outputs, _inputs):
            return [np.array([[[0, 0, 5], [5, 0, 0], [0, 0, 5]]])]

    audio = np.tile(np.array([-0.3, 0.3], dtype=np.float32), 250)
    words, status = align_sentence(WrongTranscript(), {"<pad>": 0, "A": 1, "B": 2}, audio, "A")
    assert words == []
    assert status == "transcript mismatch: BB"


def test_reader_offsets_count_utf16_units():
    class Voice:
        def run(self, _outputs, _inputs):
            return [np.eye(4)[[[1, 2, 3, 1, 2]]]]

    audio = np.tile(np.array([-0.3, 0.3], dtype=np.float32), 1000)
    words, _ = align_sentence(Voice(), {"<pad>": 0, "G": 1, "O": 2, "|": 3}, audio, "📚 Go 🐈 go.")
    assert [(w["start"], w["end"]) for w in words] == [(3, 5), (9, 11)]


def test_phone_export_omits_recognized_text_and_keeps_fallback():
    data = player_file(
        {
            "chapter": 1,
            "schema": 1,
            "offset_unit": "utf16",
            "chapter_sha256": "a",
            "audio_sha256": "b",
            "sentences": [{"sid": 1, "status": "transcript mismatch: SECRET", "words": []}],
        }
    )
    assert data["sentences"] == [{"sid": 1, "status": "fallback", "words": []}]
