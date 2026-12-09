import json

import numpy as np
from dev.recorded_word_alignment import align_sentence


def test_repeated_words_keep_their_greedy_frames_with_outer_separators():
    class RepeatedWords:
        def run(self, _outputs, _inputs):
            token_ids = [3, 1, 1, 2, 3, 1, 2, 3, 0]
            return [np.eye(4)[[token_ids]]]

    audio = np.tile(np.array([-0.3, 0.3], dtype=np.float32), 250)
    ranges, status = align_sentence(
        RepeatedWords(), {"<pad>": 0, "G": 1, "O": 2, "|": 3}, audio, "Go, go!",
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
