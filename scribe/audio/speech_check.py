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

"""Conservative pre-assembly speech sanity checks (WP7).

Rust or NumPy inspection of a single synthesized mono float32 24 kHz sentence
before chapter assembly. Returns stable reason codes for clear synthesis
defects while avoiding false alarms on quiet dialogue, brief interjections,
ordinary narration, punctuation, and natural low-level tails.
"""

from __future__ import annotations

import math
import re

import numpy as np

from audio import native
from tts.base import SAMPLE_RATE

#: Canonical reason codes returned by :func:`inspect_speech`.
REASON_CODES: tuple[str, ...] = (
    "silence",
    "clipping",
    "too_short",
    "too_long",
    "gap",
    "level_jump",
)

#: Frame duration for RMS envelope analysis (20 ms at 24 kHz = 480 samples).
FRAME_SAMPLES = SAMPLE_RATE // 50
FRAME_DURATION_S = FRAME_SAMPLES / SAMPLE_RATE

# Silence thresholds (conservative so whispers / quiet dialogue pass).
SILENCE_RMS_THRESHOLD = 0.0025  # ~ -52 dBFS overall RMS
SILENCE_PEAK_THRESHOLD = 0.01  # ~ -40 dBFS peak
SILENCE_ACTIVE_FRAME_RMS = 0.004  # ~ -48 dBFS per-frame activity floor
SILENCE_MIN_ACTIVE_S = 0.06  # 60 ms active speech needed for >= 0.4 s clip
SILENCE_MIN_ACTIVE_FRAC = 0.08

# Hard clipping thresholds (repeated flat-topped excursions near full scale).
CLIP_THRESHOLD = 0.995  # ~ -0.04 dBFS
CLIP_MIN_RUN_SAMPLES = 3  # consecutive samples at/above threshold
CLIP_MIN_RUNS = 4  # repeated hard-clipped peaks
CLIP_LONG_RUN_SAMPLES = 24  # 1 ms continuous rail saturation
CLIP_MIN_TOTAL_SAMPLES = 48  # 2 ms total clipped samples
CLIP_MIN_ACTIVE_RATIO = 0.002  # 0.2% of active samples

# Duration vs text bounds (normalized to speed = 1.0).
MIN_UTTERANCE_S = 0.08  # floor for brief interjections (< 12 chars)
SHORT_TEXT_CHARS = 12
MAX_SPOKEN_CPS = 40.0  # ~ 500 WPM upper ceiling
MIN_SPOKEN_CPS = 4.5  # ~ 55 WPM lower floor
TOO_LONG_BASE_S = 2.0  # onset/release + interjection slack

# Internal gap thresholds (normalized to speed = 1.0).
GAP_BASE_S = 1.2
GAP_HEAVY_PUNCT_S = 1.8
GAP_ABS_FLOOR_RMS = 0.002  # ~ -54 dBFS
GAP_ABS_CEIL_RMS = 0.01  # ~ -40 dBFS
GAP_REL_TO_SPEECH = 0.06  # ~ -24 dB below sentence speech level

# Sustained intra-sentence level jump thresholds.
LEVEL_ACTIVE_RMS = 0.006  # ~ -44.4 dBFS; excludes breath, keeps quiet speech
LEVEL_WINDOW_FRAMES = 18  # 360 ms of active speech per window
LEVEL_TRIM_START_FRAMES = 5  # 100 ms minimum onset trim
LEVEL_TRIM_START_MAX_FRAMES = 15  # 300 ms maximum onset trim
LEVEL_TRIM_END_FRAMES = 10  # 200 ms minimum tail trim
LEVEL_TRIM_END_MAX_FRAMES = 25  # 500 ms maximum natural fade-out trim
LEVEL_JUMP_DB = 15.0  # ~ 5.6x sustained amplitude ratio

_ELLIPSIS_RE = re.compile(r"\.\.\.|…")
_DASH_RE = re.compile(r"--|[—–]")
_CLAUSE_PUNCT_RE = re.compile(r"[,;:!?.]")


def _text_metrics(text: str) -> tuple[int, int, float, bool]:
    """Return ``(spoken_chars, max_spoken_chars, punct_slack_s, has_heavy_punct)``."""
    letters = sum(1 for ch in text if ch.isalpha())
    digits = sum(1 for ch in text if ch.isdigit())
    spoken_chars = letters + digits
    max_spoken_chars = letters + 5 * digits

    ellipses = len(_ELLIPSIS_RE.findall(text))
    dashes = len(_DASH_RE.findall(text))
    cleaned = _ELLIPSIS_RE.sub("", text)
    clauses = len(_CLAUSE_PUNCT_RE.findall(cleaned))

    punct_slack_s = 0.6 * ellipses + 0.4 * dashes + 0.25 * clauses
    has_heavy_punct = (ellipses + dashes) > 0
    return spoken_chars, max_spoken_chars, punct_slack_s, has_heavy_punct


def _frame_rms(samples: np.ndarray) -> np.ndarray:
    """Compute non-overlapping 20 ms frame RMS values."""
    n_frames = samples.size // FRAME_SAMPLES
    if n_frames == 0:
        return np.zeros(0, dtype=np.float32)
    frames = samples[: n_frames * FRAME_SAMPLES].reshape(n_frames, FRAME_SAMPLES)
    return np.sqrt(np.mean(frames.astype(np.float64) ** 2, axis=1)).astype(np.float32)


def _check_silence(
    samples: np.ndarray,
    frame_rms: np.ndarray,
    duration_s: float,
) -> bool:
    if samples.size == 0:
        return True
    overall_rms = float(np.sqrt(np.mean(samples.astype(np.float64) ** 2)))
    peak = float(np.max(np.abs(samples)))
    if overall_rms < SILENCE_RMS_THRESHOLD and peak < SILENCE_PEAK_THRESHOLD:
        return True
    if frame_rms.size > 0:
        active_frames = int(np.count_nonzero(frame_rms >= SILENCE_ACTIVE_FRAME_RMS))
        if active_frames == 0:
            return True
        active_s = active_frames * FRAME_DURATION_S
        active_frac = active_frames / frame_rms.size
        if (
            duration_s >= 0.4
            and active_s < SILENCE_MIN_ACTIVE_S
            and active_frac < SILENCE_MIN_ACTIVE_FRAC
        ):
            return True
    return False


def _check_clipping(samples: np.ndarray, frame_rms: np.ndarray) -> bool:
    if samples.size == 0:
        return False
    clipped = np.abs(samples) >= CLIP_THRESHOLD
    clipped_count = int(np.count_nonzero(clipped))
    if clipped_count < CLIP_MIN_RUN_SAMPLES:
        return False

    padded = np.concatenate(([False], clipped, [False]))
    diff = np.diff(padded.astype(np.int8))
    starts = np.flatnonzero(diff == 1)
    ends = np.flatnonzero(diff == -1)
    run_lengths = ends - starts
    if run_lengths.size > 0 and int(np.max(run_lengths)) >= CLIP_LONG_RUN_SAMPLES:
        return True
    hard_runs = int(np.count_nonzero(run_lengths >= CLIP_MIN_RUN_SAMPLES))
    if hard_runs >= CLIP_MIN_RUNS:
        return True

    if clipped_count >= CLIP_MIN_TOTAL_SAMPLES:
        active_frames = int(np.count_nonzero(frame_rms >= SILENCE_ACTIVE_FRAME_RMS))
        active_samples = active_frames * FRAME_SAMPLES if active_frames > 0 else samples.size
        if clipped_count / max(active_samples, 1) >= CLIP_MIN_ACTIVE_RATIO:
            return True
    return False


def _check_duration(
    duration_s: float,
    eff_speed: float,
    spoken_chars: int,
    max_spoken_chars: int,
    punct_slack_s: float,
) -> tuple[bool, bool]:
    norm_duration_s = duration_s * eff_speed

    if spoken_chars < SHORT_TEXT_CHARS:
        min_expected_s = MIN_UTTERANCE_S
    else:
        min_expected_s = max(0.20, spoken_chars / MAX_SPOKEN_CPS)
    too_short = norm_duration_s < min_expected_s

    max_expected_s = TOO_LONG_BASE_S + (max_spoken_chars / MIN_SPOKEN_CPS) + punct_slack_s
    too_long = norm_duration_s > max_expected_s
    return too_short, too_long


def _check_gap(
    frame_rms: np.ndarray,
    eff_speed: float,
    has_heavy_punct: bool,
) -> bool:
    if frame_rms.size < 3:
        return False
    nonzero = frame_rms[frame_rms >= SILENCE_ACTIVE_FRAME_RMS]
    if nonzero.size < 2:
        return False
    speech_ref = float(np.percentile(nonzero, 85))
    gap_thresh = max(GAP_ABS_FLOOR_RMS, min(GAP_ABS_CEIL_RMS, speech_ref * GAP_REL_TO_SPEECH))
    active_thresh = max(SILENCE_ACTIVE_FRAME_RMS, min(0.02, speech_ref * 0.15))

    active_idx = np.flatnonzero(frame_rms >= active_thresh)
    if active_idx.size < 2:
        return False
    first_active = int(active_idx[0])
    last_active = int(active_idx[-1])
    if last_active - first_active < 2:
        return False

    interior = frame_rms[first_active : last_active + 1]
    is_gap = interior < gap_thresh
    if not np.any(is_gap):
        return False

    padded = np.concatenate(([False], is_gap, [False]))
    diff = np.diff(padded.astype(np.int8))
    starts = np.flatnonzero(diff == 1)
    ends = np.flatnonzero(diff == -1)
    longest_gap_s = int(np.max(ends - starts)) * FRAME_DURATION_S

    limit_s = (GAP_HEAVY_PUNCT_S if has_heavy_punct else GAP_BASE_S) / eff_speed
    return longest_gap_s >= limit_s


def _check_level_jump(frame_rms: np.ndarray) -> bool:
    active_rms = frame_rms[frame_rms >= LEVEL_ACTIVE_RMS]
    trim_start = min(
        LEVEL_TRIM_START_MAX_FRAMES,
        max(LEVEL_TRIM_START_FRAMES, int(0.10 * active_rms.size)),
    )
    trim_end = min(
        LEVEL_TRIM_END_MAX_FRAMES,
        max(LEVEL_TRIM_END_FRAMES, int(0.18 * active_rms.size)),
    )
    if active_rms.size - trim_start - trim_end < 2 * LEVEL_WINDOW_FRAMES:
        return False

    trimmed = active_rms[trim_start : active_rms.size - trim_end]
    sq = trimmed.astype(np.float64) ** 2
    csum = np.concatenate(([0.0], np.cumsum(sq)))
    win_mean_sq = (csum[LEVEL_WINDOW_FRAMES:] - csum[:-LEVEL_WINDOW_FRAMES]) / LEVEL_WINDOW_FRAMES
    win_rms = np.sqrt(np.maximum(win_mean_sq, 1e-12))
    win_db = 20.0 * np.log10(win_rms)
    return float(np.max(win_db) - np.min(win_db)) >= LEVEL_JUMP_DB


def inspect_speech(pcm: np.ndarray, text: str, speed: float = 1.0) -> list[str]:
    """Inspect a pre-assembly mono 24 kHz float32 sentence for synthesis defects.

    :param pcm: mono ``float32`` PCM samples at 24 kHz.
    :param text: source sentence text.
    :param speed: synthesis speed multiplier (default ``1.0``).
    :returns: list of stable reason codes from :data:`REASON_CODES` in
        canonical order; empty list when no defect is detected.
    """
    samples = np.asarray(pcm, dtype=np.float32).ravel()
    eff_speed = float(speed) if (math.isfinite(speed) and speed > 0.0) else 1.0
    metrics = _text_metrics(text or "")
    mask = native.speech_mask(samples, eff_speed, metrics)
    if mask is not None and mask < 1 << len(REASON_CODES):
        return [reason for i, reason in enumerate(REASON_CODES) if mask & (1 << i)]

    spoken_chars, max_spoken_chars, punct_slack_s, has_heavy_punct = metrics
    samples = np.nan_to_num(samples, nan=0.0, posinf=1.0, neginf=-1.0)
    duration_s = samples.size / SAMPLE_RATE
    frame_rms = _frame_rms(samples)

    reasons: list[str] = []

    is_silent = spoken_chars > 0 and _check_silence(samples, frame_rms, duration_s)
    if is_silent:
        reasons.append("silence")

    if _check_clipping(samples, frame_rms):
        reasons.append("clipping")

    if spoken_chars > 0:
        too_short, too_long = _check_duration(
            duration_s,
            eff_speed,
            spoken_chars,
            max_spoken_chars,
            punct_slack_s,
        )
        if too_short:
            reasons.append("too_short")
        if too_long:
            reasons.append("too_long")

    if not is_silent:
        if _check_gap(frame_rms, eff_speed, has_heavy_punct):
            reasons.append("gap")
        if _check_level_jump(frame_rms):
            reasons.append("level_jump")

    return reasons
