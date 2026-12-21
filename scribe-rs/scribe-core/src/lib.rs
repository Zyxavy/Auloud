// SPDX-License-Identifier: AGPL-3.0-or-later
//! Mono float32 audio processing for Scribe.

use std::slice;

mod speech;

pub fn peak(samples: &[f32]) -> Option<f32> {
    player_audio::peak(samples.iter().copied())
}

pub fn pcm16(samples: &[f32], voice: f32, chapter: f32, output: &mut [i16]) -> Option<usize> {
    if samples.len() != output.len() || !voice.is_finite() || !chapter.is_finite() {
        return None;
    }
    let mut count = 0;
    for (&x, dest) in samples.iter().zip(output) {
        let scaled = x * voice * chapter;
        if !scaled.is_finite() {
            return None;
        }
        *dest = ((scaled.clamp(-1.0, 1.0) * 32767.0) as i16).to_le();
        count += 1;
    }
    Some(count)
}

fn valid<T>(ptr: *const T, len: usize) -> bool {
    !ptr.is_null() && ptr.is_aligned() && len <= isize::MAX as usize / size_of::<T>()
}

/// Returns a mask in Python REASON_CODES order, or -1 for unsupported input.
///
/// # Safety
/// Input must remain readable and unchanged for len floats throughout the call.
#[no_mangle]
pub unsafe extern "C" fn scribe_inspect_speech(
    input: *const f32,
    len: usize,
    speed: f64,
    spoken: usize,
    expanded: usize,
    slack: f64,
    heavy: bool,
) -> i32 {
    if !valid(input, len) || !speed.is_finite() || speed <= 0.0 {
        return -1;
    }
    let samples = unsafe { slice::from_raw_parts(input, len) };
    speech::inspect_speech(samples, speed, spoken, expanded, slack, heavy)
}

/// Returns the sample count or -1 on failure.
///
/// # Safety
/// Input must be readable for len floats and result writable for one float.
/// Buffers must be disjoint and remain valid throughout the call.
#[no_mangle]
pub unsafe extern "C" fn scribe_peak(input: *const f32, len: usize, result: *mut f32) -> isize {
    if !valid(input, len) || !valid(result, 1) {
        return -1;
    }
    let Some(value) = peak(unsafe { slice::from_raw_parts(input, len) }) else {
        return -1;
    };
    unsafe { result.write(value) };
    len as isize
}

/// Returns the sample count or -1 on failure. Discard output on failure.
///
/// # Safety
/// Input and output must be disjoint, valid for the given element counts,
/// and exclusively available for reading and writing respectively.
#[no_mangle]
pub unsafe extern "C" fn scribe_pcm16(
    input: *const f32,
    len: usize,
    voice: f32,
    chapter: f32,
    output: *mut i16,
    capacity: usize,
) -> isize {
    if len != capacity || !valid(input, len) || !valid(output, capacity) {
        return -1;
    }
    let samples = unsafe { slice::from_raw_parts(input, len) };
    let dest = unsafe { slice::from_raw_parts_mut(output, capacity) };
    pcm16(samples, voice, chapter, dest).map_or(-1, |n| n as isize)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn peak_and_truncated_samples() {
        let input = [-2., -0.5, 0., 0.5, 2.];
        assert_eq!(peak(&input), Some(2.));
        assert_eq!(peak(&[]), Some(0.));
        let mut dest = [0; 5];
        assert_eq!(pcm16(&input, 2., 0.5, &mut dest), Some(5));
        assert_eq!(dest.map(i16::from_le), [-32767, -16383, 0, 16383, 32767]);
    }

    #[test]
    fn invalid_input_and_capacity() {
        assert_eq!(peak(&[f32::NAN]), None);
        assert_eq!(pcm16(&[f32::MAX], 2., 0., &mut [0]), None);
        let mut dest = [42];
        let input = [1., 2.];
        assert_eq!(
            unsafe { scribe_pcm16(input.as_ptr(), 2, 1., 1., dest.as_mut_ptr(), 1) },
            -1
        );
        assert_eq!(dest, [42]);
        assert_eq!(unsafe { scribe_peak(std::ptr::null(), 1, &mut 0.) }, -1);
    }
}
