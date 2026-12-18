// SPDX-License-Identifier: Apache-2.0

/// Largest absolute amplitude, zero for silence or empty input, or None
/// if any sample is non-finite.
#[inline]
pub fn peak(samples: impl IntoIterator<Item = f32>) -> Option<f32> {
    // Absolute IEEE-754 bit patterns sort by magnitude, with NaN and infinity last.
    let bits = samples
        .into_iter()
        .map(|x| x.abs().to_bits())
        .max()
        .unwrap_or(0);
    let value = f32::from_bits(bits);
    value.is_finite().then_some(value)
}

fn decode(code: i16) -> f32 {
    (code as f64 * (1.0 / 32767.0)) as f32
}

/// Decode little-endian mono PCM16, resample to Kotlin's exact sample count,
/// and return the peak after book gain and chapter cap. Null output measures
/// only. A negative return signals failure. Discard any partial output.
///
/// # Safety
/// Null input, invalid lengths, misalignment and overlap are checked before
/// access. For accepted ranges, input must remain readable and immutable
/// for `bytes` bytes in one allocation. Non-null output must be aligned and
/// exclusively writable for `samples` floats in one allocation disjoint from
/// input. Neither pointer is retained.
#[no_mangle]
pub unsafe extern "C" fn player_sentence(
    input: *const u8,
    bytes: usize,
    output: *mut f32,
    samples: usize,
    gain: f64,
    cap: f64,
) -> f32 {
    if !gain.is_finite() || gain <= 0.0 || !cap.is_finite() || cap <= 0.0 {
        return -1.0;
    }
    if bytes == 0 && samples == 0 {
        return 0.0;
    }
    if input.is_null()
        || bytes == 0
        || bytes & 1 != 0
        || bytes > isize::MAX as usize
        || samples == 0
        || samples > isize::MAX as usize / size_of::<f32>()
        || !output.is_aligned()
    {
        return -1.0;
    }

    let Some(input_end) = input.addr().checked_add(bytes) else {
        return -1.0;
    };
    if !output.is_null() {
        let Some(output_end) = output.addr().checked_add(samples * size_of::<f32>()) else {
            return -1.0;
        };
        if output.addr() < input_end && input.addr() < output_end {
            return -1.0;
        }
    }

    // Each pair has byte alignment. Kotlin rounds the decoded value to Float.
    let pcm = unsafe { std::slice::from_raw_parts(input.cast::<[u8; 2]>(), bytes / 2) };
    let scale = |sample: f32| {
        let gained = (sample as f64 * gain) as f32;
        (gained as f64 * cap) as f32
    };
    let render = |(j, sample): (usize, f32)| {
        let value = scale(sample);
        if !output.is_null() {
            unsafe { output.add(j).write(value) };
        }
        value
    };
    let level = if pcm.len() == samples {
        if output.is_null() {
            // Both gains are positive. Only the loudest code needs scaling.
            let max = pcm
                .iter()
                .map(|&pair| i16::from_le_bytes(pair).unsigned_abs())
                .max()
                .unwrap_or(0);
            Some(scale(decode(max as i16).abs()))
        } else {
            peak(
                pcm.iter()
                    .map(|&pair| decode(i16::from_le_bytes(pair)))
                    .enumerate()
                    .map(render),
            )
        }
    } else {
        let last = pcm.len() - 1;
        let step = last as f64 / (samples - 1).max(1) as f64;
        let interpolated = (0..samples).map(|j| {
            let pos = j as f64 * step;
            let lo = (pos as usize).min(last);
            let hi = (lo + 1).min(last);
            let frac = pos - lo as f64;
            let a = decode(i16::from_le_bytes(pcm[lo])) as f64;
            let b = decode(i16::from_le_bytes(pcm[hi])) as f64;
            (a * (1.0 - frac) + b * frac) as f32
        });
        if output.is_null() {
            peak(interpolated).map(scale)
        } else {
            peak(interpolated.enumerate().map(render))
        }
    };
    level.filter(|x| x.is_finite()).unwrap_or(-1.0)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ptr::{null, null_mut};

    #[test]
    fn reciprocal_matches_float_division_for_every_pcm_code() {
        for code in i16::MIN..=i16::MAX {
            assert_eq!(decode(code), code as f32 / 32767.0);
        }
    }

    #[test]
    fn peak_rejects_nonfinite_samples() {
        assert_eq!(peak([]), Some(0.0));
        assert_eq!(peak([0.5, -1.2]), Some(1.2));
        for bad in [f32::NAN, f32::INFINITY, f32::NEG_INFINITY] {
            assert_eq!(peak([1.0, bad]), None);
        }
    }

    fn check(input: &[u8], gain: f64, cap: f64, expected: &[f32], amplitude: f32) {
        let mut out = vec![f32::NAN; expected.len()];
        for buffer in [null_mut(), out.as_mut_ptr()] {
            let result = unsafe {
                player_sentence(input.as_ptr(), input.len(), buffer, out.len(), gain, cap)
            };
            assert_eq!(result, amplitude);
        }
        assert_eq!(out, expected);
    }

    #[test]
    fn decodes_signed_pcm_and_interpolates_between_endpoints() {
        let min = -32768.0_f32 / 32767.0;
        check(&[0, 128, 255, 127], 1.0, 1.0, &[min, 1.0], -min);
        let pair = [1, 128, 255, 127];
        check(&pair, 2.0, 0.25, &[-0.5, -0.25, 0.0, 0.25, 0.5], 0.5);
        check(&pair, 1.0, 1.0, &[-1.0], 1.0);
        check(&[], 1.0, 1.0, &[], 0.0);
    }

    #[test]
    fn repeats_one_sample_with_separate_gain_rounding() {
        let expected = 0.000083315535_f32;
        check(&[3, 0], 1.3, 0.7, &[expected; 3], expected);
    }

    #[test]
    fn rejects_invalid_lengths_pointers_and_gains() {
        let pcm = [255, 127];
        let input = pcm.as_ptr();
        let mut shared = 0.0_f32;
        let buffer = &raw mut shared;
        unsafe {
            assert!(player_sentence(buffer.cast(), 2, buffer, 1, 1.0, 1.0) < 0.0);
            assert!(player_sentence(null(), 2, null_mut(), 1, 1.0, 1.0) < 0.0);
            for (bytes, samples) in [(1, 1), (0, 1), (2, 0), (usize::MAX - 1, 1), (2, usize::MAX)] {
                assert!(player_sentence(input, bytes, null_mut(), samples, 1.0, 1.0) < 0.0);
            }
            for (gain, cap) in [
                (f64::NAN, 1.0),
                (1.0, f64::INFINITY),
                (f64::MAX, 0.1),
                (1.0, f64::MAX),
            ] {
                assert!(player_sentence(input, 2, null_mut(), 1, gain, cap) < 0.0);
            }
        }
    }
}
