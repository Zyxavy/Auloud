# Auloud Scribe: turns ebooks into multi-voice audiobooks (PC tool).
# Copyright (C) 2026 Zyxavy
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU Affero General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
# GNU Affero General Public License for more details.
#
# You should have received a copy of the GNU Affero General Public License
# along with this program.  If not, see <https://www.gnu.org/licenses/>.

"""Deterministic synthetic tests for pre-assembly speech checks (WP7)."""

from __future__ import annotations

import numpy as np
import pytest

from audio import native, speech_check
from audio.speech_check import FRAME_SAMPLES, REASON_CODES
from tts.base import SAMPLE_RATE


@pytest.fixture(autouse=True, params=["numpy", "native"])
def backend(request, monkeypatch):
    if request.param == "numpy":
        monkeypatch.setattr(native, "_library", lambda: None)
    elif not hasattr(native._library(), "scribe_inspect_speech"):
        pytest.skip("Build scribe-core in release mode for speech parity")


def inspect_speech(pcm, text, speed=1.0):
    with pytest.MonkeyPatch.context() as patch:
        patch.setattr(native, "_library", lambda: None)
        expected = speech_check.inspect_speech(pcm, text, speed)
    if native.available():
        with pytest.MonkeyPatch.context() as patch:

            def unexpected_fallback(*args):
                pytest.fail("Expected native inspection")

            patch.setattr(speech_check, "_frame_rms", unexpected_fallback)
            assert speech_check.inspect_speech(pcm, text, speed) == expected
    return expected


@pytest.mark.parametrize("length", [23, 24])
def test_clip_run_at_frame_boundary(length):
    pcm = np.full(2400, 0.1, dtype="f4")
    pcm[470 : 470 + length] = -0.995
    assert inspect_speech(pcm, "Ah") == (["clipping"] if length == 24 else [])


@pytest.mark.parametrize("count", [47, 48])
def test_clip_total_and_active_ratio(count):
    pcm = np.full(SAMPLE_RATE, 0.1, dtype="f4")
    pcm[: 2 * count : 2] = 1
    assert inspect_speech(pcm, "Ah") == (["clipping"] if count == 48 else [])
    assert inspect_speech(np.pad(pcm, (0, FRAME_SAMPLES), constant_values=0.1), "Ah") == []


@pytest.mark.parametrize("frames", [59, 60, 89, 90])
def test_gap_boundary(frames):
    pcm = np.repeat(np.array([0.1] * 10 + [0.0] * frames + [0.1] * 10, "f4"), FRAME_SAMPLES)
    assert inspect_speech(pcm, "Café ² again") == (["gap"] if frames >= 60 else [])
    assert inspect_speech(pcm, "Café ²… again") == (["gap"] if frames >= 90 else [])


@pytest.mark.parametrize("speed", [0, -1, np.inf, np.nan])
def test_nonfinite_and_duration_boundary(speed):
    pcm = np.full(1920, np.nan, dtype="f4")
    pcm[:24] = -np.inf
    assert inspect_speech(pcm, "A", speed) == ["clipping"]
    assert inspect_speech(pcm[:-1], "A", speed) == ["clipping", "too_short"]


@pytest.mark.parametrize("frames", [25, 26])
def test_active_fraction_boundary(frames):
    pcm = np.zeros(frames * FRAME_SAMPLES, "f4")
    pcm[:FRAME_SAMPLES] = 0.1
    pcm[FRAME_SAMPLES : 2 * FRAME_SAMPLES] = 0.004
    assert inspect_speech(pcm, "Ah") == (["silence"] if frames == 26 else [])


@pytest.mark.parametrize("db", [14.999, 15.001])
def test_level_boundary(db):
    pcm = np.full(2 * SAMPLE_RATE, 0.01, "f4")
    pcm[:SAMPLE_RATE] *= 10 ** (db / 20)
    assert inspect_speech(pcm, "Ah") == (["level_jump"] if db > 15 else [])


def test_unicode_duration_boundary():
    pcm = np.full(4 * SAMPLE_RATE, 0.1, "f4")
    # Four letters and one expanded digit permit exactly four seconds.
    assert inspect_speech(pcm, "Café²") == []
    assert inspect_speech(np.append(pcm, np.float32(0.1)), "Café²") == ["too_long"]


def test_unavailable_symbol_and_unaligned_buffer(monkeypatch):
    pcm = np.ndarray(1920, dtype="f4", buffer=bytearray(1920 * 4 + 1), offset=1)
    assert speech_check.inspect_speech(pcm, "A") == ["silence"]
    monkeypatch.setattr(native, "_library", object)
    assert speech_check.inspect_speech(pcm.copy(), "A") == ["silence"]


def _synth_speech(
    duration_s: float,
    *,
    rms: float = 0.12,
    f0_hz: float = 165.0,
    syllable_hz: float = 4.2,
    mod_depth: float = 0.45,
    lead_silence_s: float = 0.04,
    tail_silence_s: float = 0.06,
    seed: int = 0,
) -> np.ndarray:
    """Build a deterministic speech-like voiced waveform with syllable modulation."""
    rng = np.random.default_rng(seed)
    n_total = int(round(duration_s * SAMPLE_RATE))
    if n_total <= 0:
        return np.zeros(0, dtype=np.float32)

    n_lead = min(int(round(lead_silence_s * SAMPLE_RATE)), n_total // 4)
    n_tail = min(int(round(tail_silence_s * SAMPLE_RATE)), n_total // 4)
    n_body = max(n_total - n_lead - n_tail, 1)

    t = np.arange(n_body, dtype=np.float64) / SAMPLE_RATE
    carrier = (
        0.60 * np.sin(2.0 * np.pi * f0_hz * t)
        + 0.28 * np.sin(2.0 * np.pi * (2.0 * f0_hz) * t + 0.4)
        + 0.12 * np.sin(2.0 * np.pi * (3.0 * f0_hz) * t + 1.1)
    )
    envelope = (1.0 - mod_depth) + mod_depth * (0.5 + 0.5 * np.sin(2.0 * np.pi * syllable_hz * t))
    breath = rng.normal(0.0, 0.03, size=n_body)
    body = (carrier + breath) * envelope

    # Smooth onset/offset ramps (15 ms) to avoid synthetic edge clicks.
    ramp = min(int(0.015 * SAMPLE_RATE), n_body // 4)
    if ramp > 1:
        body[:ramp] *= np.linspace(0.0, 1.0, ramp)
        body[-ramp:] *= np.linspace(1.0, 0.0, ramp)

    cur_rms = float(np.sqrt(np.mean(body * body)))
    if cur_rms > 0.0:
        body = body * (rms / cur_rms)

    out = np.zeros(n_total, dtype=np.float32)
    out[n_lead : n_lead + n_body] = body.astype(np.float32)
    return out


def _insert_gap(pcm: np.ndarray, start_s: float, gap_s: float) -> np.ndarray:
    """Insert dead silence of ``gap_s`` seconds at ``start_s``."""
    idx = min(max(int(round(start_s * SAMPLE_RATE)), 0), pcm.size)
    gap = np.zeros(int(round(gap_s * SAMPLE_RATE)), dtype=np.float32)
    return np.concatenate((pcm[:idx], gap, pcm[idx:]))


# ---------------------------------------------------------------------------
# Clean speech: must produce no false alarms
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("text", "duration_s", "speed", "rms"),
    [
        ("The train arrived at the station on time.", 2.6, 1.0, 0.12),
        ("She opened the heavy oak door and stepped into the quiet hall.", 4.1, 1.0, 0.11),
        ("The train arrived at the station on time.", 3.5, 0.75, 0.12),
        ("The train arrived at the station on time.", 1.7, 1.5, 0.12),
        ("The train arrived at the station on time.", 1.3, 2.0, 0.12),
        # Quiet dialogue and soft whisper.
        ('"Keep your voice down," she whispered.', 2.5, 1.0, 0.018),
        ('"Are you sure?" he breathed.', 1.9, 1.0, 0.009),
        # Brief interjections (short and drawn-out).
        ("Oh!", 0.18, 1.0, 0.14),
        ("Oh!", 1.20, 1.0, 0.10),
        ("No.", 0.22, 1.0, 0.12),
        ("Yes!", 0.30, 1.0, 0.15),
        ("Hm.", 0.45, 1.0, 0.05),
        ("Wait!", 0.35, 1.0, 0.16),
        # Punctuation, numbers, and quotes.
        ('"Well," he muttered, "I suppose that works."', 3.1, 1.0, 0.10),
        ("In 1984, she paid $42.50 for the ticket.", 3.4, 1.0, 0.12),
        ("...", 0.30, 1.0, 0.0),
        ("", 0.0, 1.0, 0.0),
    ],
)
def test_clean_speech_no_false_alarms(
    text: str,
    duration_s: float,
    speed: float,
    rms: float,
) -> None:
    pcm = _synth_speech(duration_s, rms=rms, seed=42)
    assert inspect_speech(pcm, text, speed=speed) == []


def test_clean_dramatic_punctuation_pauses() -> None:
    # 0.9 s internal pause on an ellipsis and 0.7 s on an em-dash are natural.
    part1 = _synth_speech(0.8, rms=0.11, lead_silence_s=0.02, tail_silence_s=0.02, seed=1)
    part2 = _synth_speech(1.4, rms=0.11, lead_silence_s=0.02, tail_silence_s=0.02, seed=2)
    ellipsis_gap = np.zeros(int(0.95 * SAMPLE_RATE), dtype=np.float32)
    ellipsis_pcm = np.concatenate((part1, ellipsis_gap, part2))
    assert inspect_speech(ellipsis_pcm, "Wait... I think I heard footsteps.") == []

    dash_pcm = np.concatenate((part1, np.zeros(int(0.75 * SAMPLE_RATE), dtype=np.float32), part2))
    assert inspect_speech(dash_pcm, "She paused — then turned back.") == []


def test_clean_natural_low_level_tails() -> None:
    # Leading low-level breath + normal speech + 0.8 s soft trailing fade-out.
    rng = np.random.default_rng(7)
    lead_breath = rng.normal(0.0, 0.004, size=int(0.45 * SAMPLE_RATE)).astype(np.float32)
    body = _synth_speech(2.2, rms=0.12, lead_silence_s=0.0, tail_silence_s=0.0, seed=7)
    tail_len = int(0.8 * SAMPLE_RATE)
    t = np.linspace(0.0, 1.0, tail_len)
    tail_carrier = _synth_speech(0.8, rms=0.06, lead_silence_s=0.0, tail_silence_s=0.0, seed=8)
    tail = (tail_carrier[:tail_len] * np.exp(-3.5 * t)).astype(np.float32)
    pcm = np.concatenate((lead_breath, body, tail))
    assert inspect_speech(pcm, "The lantern flickered out in the dark.") == []


def test_clean_brief_emphasized_word_not_level_jump() -> None:
    # A single 220 ms word emphasized by +9 dB inside ordinary narration.
    pcm = _synth_speech(2.8, rms=0.09, seed=11)
    start = int(1.1 * SAMPLE_RATE)
    end = start + int(0.22 * SAMPLE_RATE)
    pcm[start:end] *= float(10.0 ** (9.0 / 20.0))
    assert inspect_speech(pcm, "She told him never to open that door again.") == []


def test_clean_isolated_transient_not_clipping() -> None:
    pcm = _synth_speech(2.2, rms=0.12, seed=12)
    # Two isolated single-sample overshoots do not count as repeated hard clipping.
    pcm[1000] = 0.999
    pcm[20000] = -0.999
    assert inspect_speech(pcm, "He knocked once on the windowpane.") == []


# ---------------------------------------------------------------------------
# Defective speech: must trigger the corresponding reason code
# ---------------------------------------------------------------------------


def test_detects_silence_variants() -> None:
    text = "The morning fog settled over the harbor."
    assert "silence" in inspect_speech(np.zeros(0, dtype=np.float32), text)
    assert inspect_speech(np.zeros(2 * SAMPLE_RATE, dtype=np.float32), text) == ["silence"]

    rng = np.random.default_rng(100)
    hum = rng.normal(0.0, 0.001, size=2 * SAMPLE_RATE).astype(np.float32)
    assert inspect_speech(hum, text) == ["silence"]

    # Mostly dead silence with a single stray 10-sample click.
    click_only = np.zeros(2 * SAMPLE_RATE, dtype=np.float32)
    click_only[12000:12010] = 0.4
    assert inspect_speech(click_only, text) == ["silence"]


def test_detects_repeated_hard_clipping() -> None:
    text = "Stand back from the edge right now!"
    raw = _synth_speech(2.1, rms=0.15, seed=21)
    clipped = np.clip(raw * 4.5, -1.0, 1.0).astype(np.float32)
    assert inspect_speech(clipped, text) == ["clipping"]

    # Int16 rail clipping (~0.99997) is also caught.
    int16_clipped = np.clip(raw * 4.0, -32767.0 / 32768.0, 32767.0 / 32768.0).astype(np.float32)
    assert inspect_speech(int16_clipped, text) == ["clipping"]


def test_detects_too_short_and_speed_scaling() -> None:
    long_text = "She walked slowly across the courtyard and looked up at the clock tower."
    truncated = _synth_speech(0.45, rms=0.12, seed=31)
    assert inspect_speech(truncated, long_text) == ["too_short"]

    # Brief interjection truncated to 30 ms.
    blip = _synth_speech(0.03, rms=0.12, lead_silence_s=0.0, tail_silence_s=0.0, seed=32)
    assert "too_short" in inspect_speech(blip, "Oh!")

    # At speed=0.6, a 1.5 s render of a long sentence is normalized to 0.9 s -> too_short.
    short_slow = _synth_speech(1.5, rms=0.12, seed=33)
    assert inspect_speech(short_slow, long_text, speed=0.6) == ["too_short"]


def test_detects_too_long_and_speed_scaling() -> None:
    text = "The door closed behind him."
    runaway = _synth_speech(11.0, rms=0.12, seed=41)
    assert inspect_speech(runaway, text) == ["too_long"]

    # Brief interjection with runaway hallucination.
    runaway_oh = _synth_speech(4.5, rms=0.12, seed=42)
    assert inspect_speech(runaway_oh, "Oh!") == ["too_long"]

    # At speed=1.6, a 6.5 s render of a short sentence normalizes to 10.4 s -> too_long.
    runaway_fast = _synth_speech(6.5, rms=0.12, seed=43)
    assert inspect_speech(runaway_fast, text, speed=1.6) == ["too_long"]


def test_detects_internal_gap() -> None:
    text = "The train arrived at the station on time."
    base = _synth_speech(2.4, rms=0.12, seed=51)
    with_gap = _insert_gap(base, start_s=1.1, gap_s=1.5)
    assert inspect_speech(with_gap, text) == ["gap"]

    # Heavy punctuation raises the bar, but a 2.2 s dead-air dropout is still caught.
    ellipsis_text = "Wait... I think I heard footsteps in the hall."
    with_big_gap = _insert_gap(base, start_s=1.0, gap_s=2.2)
    assert inspect_speech(with_big_gap, ellipsis_text) == ["gap"]


def test_detects_sustained_level_jump() -> None:
    text = "He started speaking clearly and then his voice suddenly dropped away."
    loud_half = _synth_speech(1.5, rms=0.18, lead_silence_s=0.02, tail_silence_s=0.0, seed=61)
    quiet_half = _synth_speech(1.5, rms=0.015, lead_silence_s=0.0, tail_silence_s=0.02, seed=62)
    drop_pcm = np.concatenate((loud_half, quiet_half))
    assert inspect_speech(drop_pcm, text) == ["level_jump"]

    surge_pcm = np.concatenate((quiet_half, loud_half))
    assert inspect_speech(surge_pcm, text) == ["level_jump"]


# ---------------------------------------------------------------------------
# Contract invariants and corpus rates
# ---------------------------------------------------------------------------


def test_multiple_defects_canonical_order_and_purity() -> None:
    text = "Short sentence here."
    base = _synth_speech(5.0, rms=0.15, seed=71)
    defective = np.clip(base * 4.5, -1.0, 1.0).astype(np.float32)
    defective = _insert_gap(defective, start_s=2.0, gap_s=2.5)
    snapshot = defective.copy()

    reasons_first = inspect_speech(defective, text)
    reasons_second = inspect_speech(defective, text)

    assert reasons_first == ["clipping", "too_long", "gap"]
    assert reasons_second == reasons_first
    assert np.array_equal(defective, snapshot)
    assert set(reasons_first).issubset(REASON_CODES)
    assert reasons_first == [code for code in REASON_CODES if code in reasons_first]


def test_handles_non_contiguous_2d_and_non_finite_inputs() -> None:
    text = "The sky cleared before sunset."
    base = _synth_speech(2.2, rms=0.12, seed=81)
    reshaped = base.astype(np.float64).reshape(-1, 1)
    assert inspect_speech(reshaped, text) == []

    # Non-finite inf burst registers as clipping rather than crashing.
    bad = base.copy()
    bad[5000:5060] = np.inf
    assert "clipping" in inspect_speech(bad, text)


def test_synthetic_corpus_rates() -> None:
    """Verify 0% false alarms on clean corpus and 100% detection on defective corpus."""
    clean_cases: list[tuple[np.ndarray, str, float]] = [
        (_synth_speech(2.4, rms=0.12, seed=1), "The road wound through the hills.", 1.0),
        (
            _synth_speech(4.0, rms=0.10, seed=2),
            "Every lantern along the harbor wall went dark before midnight.",
            1.0,
        ),
        (_synth_speech(2.2, rms=0.015, seed=3), '"Stay quiet," she whispered.', 1.0),
        (_synth_speech(1.6, rms=0.009, seed=4), '"Who is there?" he murmured.', 1.0),
        (_synth_speech(0.20, rms=0.13, seed=5), "Oh!", 1.0),
        (_synth_speech(0.95, rms=0.10, seed=6), "Well...", 1.0),
        (_synth_speech(0.25, rms=0.14, seed=7), "No!", 1.0),
        (_synth_speech(3.2, rms=0.11, seed=8), "In 1995, the ship carried 120 passengers.", 1.0),
        (_synth_speech(1.5, rms=0.12, seed=9), "The train arrived at the station on time.", 1.6),
        (_synth_speech(3.6, rms=0.12, seed=10), "The train arrived at the station on time.", 0.7),
        (
            _insert_gap(_synth_speech(2.2, rms=0.11, seed=11), 1.0, 0.85),
            "Wait... did you hear that?",
            1.0,
        ),
        (
            _insert_gap(_synth_speech(2.2, rms=0.11, seed=12), 1.0, 0.45),
            "First, check the lock, then close the gate.",
            1.0,
        ),
    ]

    defective_cases: list[tuple[np.ndarray, str, float, str]] = [
        (np.zeros(2 * SAMPLE_RATE, dtype=np.float32), "The morning sun rose.", 1.0, "silence"),
        (
            np.random.default_rng(20).normal(0.0, 0.0008, size=2 * SAMPLE_RATE).astype(np.float32),
            "The morning sun rose.",
            1.0,
            "silence",
        ),
        (
            np.clip(_synth_speech(2.2, rms=0.15, seed=21) * 4.5, -1.0, 1.0).astype(np.float32),
            "Watch out for the falling branches!",
            1.0,
            "clipping",
        ),
        (
            np.clip(_synth_speech(2.5, rms=0.20, seed=22) * 3.5, -1.0, 1.0).astype(np.float32),
            "He shouted across the empty valley.",
            1.0,
            "clipping",
        ),
        (
            _synth_speech(0.35, rms=0.12, seed=23),
            "She walked slowly across the courtyard and looked up at the clock tower.",
            1.0,
            "too_short",
        ),
        (
            _synth_speech(0.9, rms=0.12, seed=24),
            "The captain checked the compass and adjusted the sails before the storm hit.",
            1.0,
            "too_short",
        ),
        (
            _synth_speech(11.5, rms=0.12, seed=25),
            "The door closed behind him.",
            1.0,
            "too_long",
        ),
        (
            _synth_speech(5.0, rms=0.12, seed=26),
            "Wait!",
            1.0,
            "too_long",
        ),
        (
            _insert_gap(_synth_speech(2.4, rms=0.12, seed=27), 1.1, 1.5),
            "The train arrived at the station on time.",
            1.0,
            "gap",
        ),
        (
            _insert_gap(_synth_speech(2.4, rms=0.12, seed=28), 1.0, 2.2),
            "Wait... I think I heard footsteps in the hall.",
            1.0,
            "gap",
        ),
        (
            np.concatenate(
                (
                    _synth_speech(1.5, rms=0.18, lead_silence_s=0.02, tail_silence_s=0.0, seed=29),
                    _synth_speech(1.5, rms=0.014, lead_silence_s=0.0, tail_silence_s=0.02, seed=30),
                )
            ),
            "He started speaking clearly and then his voice dropped away.",
            1.0,
            "level_jump",
        ),
        (
            np.concatenate(
                (
                    _synth_speech(1.5, rms=0.016, lead_silence_s=0.02, tail_silence_s=0.0, seed=31),
                    _synth_speech(1.5, rms=0.20, lead_silence_s=0.0, tail_silence_s=0.02, seed=32),
                )
            ),
            "She began quietly and then her volume suddenly spiked.",
            1.0,
            "level_jump",
        ),
    ]

    false_positives = sum(1 for pcm, text, speed in clean_cases if inspect_speech(pcm, text, speed))
    detected = sum(
        1
        for pcm, text, speed, expected in defective_cases
        if expected in inspect_speech(pcm, text, speed)
    )

    assert false_positives == 0
    assert detected == len(defective_cases)
