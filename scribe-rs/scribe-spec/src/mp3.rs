// SPDX-License-Identifier: AGPL-3.0-or-later
//! Experimental Layer III frame inspection. Keep ffprobe authoritative.
//! No decoding, CRC verification, resynchronization or gapless trimming.
//! Free-format streams, trailing tags and incomplete frames need fallback.

#[derive(Debug, PartialEq, Eq)]
pub struct Inspection {
    pub sample_rate: u32,
    pub channels: u8,
    pub frames: u64,
    pub duration_ms: u64,
    /// Mean header bitrate, excluding the optional Xing/Info frame.
    pub bit_rate_bps: u64,
    pub cbr_frames: bool,
}

/// Walk contiguous frames after an optional ID3v2 tag. None means use ffprobe.
/// A successful scan cannot detect damaged payloads or a missing whole frame.
pub fn inspect(mut data: &[u8]) -> Option<Inspection> {
    if data.starts_with(b"ID3") {
        let header = data.get(..10)?;
        if !matches!(header[3], 2..=4) {
            return None;
        }
        let mut size = 0usize;
        for &byte in &header[6..] {
            if byte >= 128 {
                return None;
            }
            size = size * 128 + usize::from(byte);
        }
        let footer = header[3] == 4 && header[5] & 0x10 != 0;
        data = data.get(10 + size + if footer { 10 } else { 0 }..)?;
    }

    let initial_len = data.len();
    let mut format = None;
    let mut frames = 0u64;
    let mut total_bps = 0u64;
    let mut smallest = usize::MAX;
    let mut largest = 0;
    while !data.is_empty() {
        let &[sync, flags, rates, mode] = data.first_chunk::<4>()?;
        if sync != 0xff || flags & 0xe6 != 0xe2 {
            return None;
        }
        let shift = match (flags >> 3) & 3 {
            3 => 0,
            2 => 1,
            0 => 2,
            _ => return None,
        };
        let rate = [44100u32, 48000, 32000].get(((rates >> 2) & 3) as usize)? >> shift;
        let mono = mode >> 6 == 3;
        let samples = if shift == 0 { 1152u32 } else { 576 };
        let current = (rate, if mono { 1 } else { 2 }, samples);
        if *format.get_or_insert(current) != current {
            return None;
        }
        let kbps = if shift == 0 {
            [
                32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320,
            ]
        } else {
            [8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160]
        };
        let index = (rates >> 4).checked_sub(1)?;
        let bps = kbps.get(index as usize)? * 1000u32;

        let len = (samples / 8 * bps / rate + u32::from((rates >> 1) & 1)) as usize;
        let frame = data.get(..len)?;
        let initial = data.len() == initial_len;
        data = &data[len..];
        if initial {
            let side_info = match (shift == 0, mono) {
                (true, false) => 32,
                (false, true) => 9,
                _ => 17,
            };
            let offset = 4 + side_info + if flags & 1 == 0 { 2 } else { 0 };
            if matches!(frame.get(offset..offset + 4), Some(b"Xing" | b"Info")) {
                continue;
            }
        }
        smallest = smallest.min(len);
        largest = largest.max(len);
        total_bps += u64::from(bps);
        frames += 1;
    }
    let (sample_rate, channels, samples) = format?;
    let rate = u64::from(sample_rate);
    Some(Inspection {
        sample_rate,
        channels,
        frames,
        duration_ms: (frames * u64::from(samples) * 1000 + rate / 2) / rate,
        bit_rate_bps: total_bps.checked_div(frames)?,
        cbr_frames: largest - smallest <= 1,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn skips_tags_and_counts_padding_as_cbr() {
        let mut bytes = b"ID3\x04\0\0\0\0\0\x01X".to_vec();
        for padding in [0, 1] {
            let mut frame = vec![0; 192 + padding];
            frame[..4].copy_from_slice(&[0xff, 0xf3, 0x84 + 2 * padding as u8, 0xc0]);
            bytes.extend(frame);
        }
        assert_eq!(
            inspect(&bytes),
            Some(Inspection {
                sample_rate: 24000,
                channels: 1,
                frames: 2,
                duration_ms: 48,
                bit_rate_bps: 64000,
                cbr_frames: true,
            })
        );
        bytes.pop();
        assert_eq!(inspect(&bytes), None);
    }

    #[test]
    fn falls_back_on_invalid_headers_and_tags() {
        for input in [
            b"ID3".as_slice(),
            b"ID3\x04\0\0\0\0\0\xff",
            b"\xff\xf3\xf4\xc0",
            b"\xff\xf3\x04\xc0",
            b"ftypM4A ",
        ] {
            assert_eq!(inspect(input), None);
        }
    }
}
