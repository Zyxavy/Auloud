// SPDX-License-Identifier: AGPL-3.0-or-later
//! Pre-assembly speech checks. Keep thresholds in sync with audio/speech_check.py.

const FRAME: usize = 480;
const ACTIVE: f32 = 0.004;
const SILENCE: i32 = 1;
const CLIPPING: i32 = 2;
const TOO_SHORT: i32 = 4;
const TOO_LONG: i32 = 8;
const GAP: i32 = 16;
const LEVEL_JUMP: i32 = 32;

pub fn inspect_speech(
    samples: &[f32],
    speed: f64,
    spoken: usize,
    expanded: usize,
    slack: f64,
    heavy: bool,
) -> i32 {
    let mut frames = Vec::with_capacity(samples.len() / FRAME);
    let mut peak = 0.0_f32;
    let mut energy = 0.0;
    let mut clipped = 0;
    let mut run = 0;
    let mut hard_runs = 0;
    let mut longest = 0;
    for chunk in samples.chunks(FRAME) {
        let mut sum = 0.0;
        for &x in chunk {
            let amplitude = if x.is_finite() {
                x.abs()
            } else if x.is_nan() {
                0.0
            } else {
                1.0
            };
            peak = peak.max(amplitude);
            sum += f64::from(amplitude).powi(2);
            if amplitude >= 0.995 {
                clipped += 1_usize;
                run += 1_usize;
                hard_runs += usize::from(run == 3);
                longest = longest.max(run);
            } else {
                run = 0;
            }
        }
        energy += sum;
        if chunk.len() == FRAME {
            frames.push((sum / FRAME as f64).sqrt() as f32);
        }
    }

    let duration = samples.len() as f64 / 24000.0;
    let active = frames.iter().filter(|&&x| x >= ACTIVE).count();
    let mut mask = 0;
    if spoken > 0 {
        if samples.is_empty()
            || ((energy / samples.len() as f64).sqrt() < 0.0025 && f64::from(peak) < 0.01)
            || (!frames.is_empty() && active == 0)
            || (duration >= 0.4 && active < 3 && active as f64 / (frames.len() as f64) < 0.08)
        {
            mask |= SILENCE;
        }
        let minimum = if spoken < 12 {
            0.08
        } else {
            spoken as f64 / 40.0
        };
        if duration * speed < minimum {
            mask |= TOO_SHORT;
        }
        if duration * speed > 2.0 + expanded as f64 / 4.5 + slack {
            mask |= TOO_LONG;
        }
    }
    let active_samples = if active == 0 {
        samples.len()
    } else {
        active * FRAME
    };
    if longest >= 24
        || hard_runs >= 4
        || (clipped >= 48 && clipped as f64 / active_samples as f64 >= 0.002)
    {
        mask |= CLIPPING;
    }
    if mask & SILENCE == 0 {
        if active >= 2 && has_gap(&frames, speed, heavy) {
            mask |= GAP;
        }
        if level_jump(&frames) {
            mask |= LEVEL_JUMP;
        }
    }
    mask
}

fn has_gap(frames: &[f32], speed: f64, heavy: bool) -> bool {
    let mut speech: Vec<_> = frames.iter().copied().filter(|&x| x >= ACTIVE).collect();
    speech.sort_unstable_by(f32::total_cmp);
    // Match NumPy's float32 interpolation from the nearer endpoint.
    let position = (speech.len() - 1) as f64 * 0.85;
    let i = position as usize;
    let delta = speech[i + 1] - speech[i];
    let weight = position.fract();
    let reference = f64::from(if weight < 0.5 {
        speech[i] + delta * weight as f32
    } else {
        speech[i + 1] - delta * (1.0 - weight) as f32
    });
    let gap = (reference * 0.06).clamp(0.002, 0.01) as f32;
    let active = (reference * 0.15).clamp(0.004, 0.02) as f32;
    let limit = if heavy { 1.8 } else { 1.2 } / speed;
    let Some(first) = frames.iter().position(|&x| x >= active) else {
        return false;
    };
    let last = frames.iter().rposition(|&x| x >= active).unwrap();
    let interior = &frames[first..=last];
    interior
        .split(|&level| level >= gap)
        .any(|run| run.len() as f64 * 0.02 >= limit)
}

fn level_jump(frames: &[f32]) -> bool {
    const WINDOW: usize = 18;
    let active: Vec<_> = frames.iter().copied().filter(|&x| x >= 0.006).collect();
    let start = ((active.len() as f64 * 0.10) as usize).clamp(5, 15);
    let tail = ((active.len() as f64 * 0.18) as usize).clamp(10, 25);
    if active.len() < start + tail + 2 * WINDOW {
        return false;
    }
    let mut history = [0.0; WINDOW];
    let mut sum = 0.0;
    let mut low = f64::INFINITY;
    let mut high = 0.0_f64;
    for (i, &level) in active[start..active.len() - tail].iter().enumerate() {
        sum += f64::from(level).powi(2);
        let previous = std::mem::replace(&mut history[i % WINDOW], sum);
        if i + 1 >= WINDOW {
            let mean = ((sum - previous) / WINDOW as f64).max(1e-12);
            low = low.min(mean);
            high = high.max(mean);
        }
    }
    20.0 * high.sqrt().log10() - 20.0 * low.sqrt().log10() >= 15.0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn clips_across_frames_and_partial_tail() {
        let mut pcm = [0.1; FRAME + 12];
        pcm[FRAME - 12..].fill(f32::NEG_INFINITY);
        assert_eq!(
            inspect_speech(&pcm, 1., 1, 1, 0., false),
            CLIPPING | TOO_SHORT
        );
        pcm[FRAME] = f32::NAN;
        assert_eq!(inspect_speech(&pcm, 1., 1, 1, 0., false), TOO_SHORT);
        assert_eq!(
            inspect_speech(&[], 1., 1, 1, 0., false),
            SILENCE | TOO_SHORT
        );
    }

    #[test]
    fn gap_and_level_with_punctuation_and_speed() {
        let mut pcm = vec![0.; 160 * FRAME];
        pcm[..50 * FRAME].fill(0.2);
        pcm[110 * FRAME..].fill(0.02);
        assert_eq!(
            inspect_speech(&pcm, 1., 1, 1, 0., false),
            TOO_LONG | GAP | LEVEL_JUMP
        );
        assert_eq!(inspect_speech(&pcm, 1., 20, 20, 0.6, true), LEVEL_JUMP);
        assert_eq!(
            inspect_speech(&pcm, 2., 20, 20, 0.6, true),
            GAP | LEVEL_JUMP
        );
    }
}
