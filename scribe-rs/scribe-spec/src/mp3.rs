// SPDX-License-Identifier: AGPL-3.0-or-later
//! Experimental Layer III frame inspection. Keep ffprobe authoritative.
//! No decoding, CRC verification or resynchronization.
//! Free-format streams, trailing tags and incomplete frames need fallback.

#[derive(Debug, PartialEq, Eq)]
pub struct Trim {
    pub delay_samples: u16,
    pub padding_samples: u16,
}

#[derive(Debug, PartialEq, Eq)]
pub struct Inspection {
    pub sample_rate: u32,
    pub channels: u8,
    pub frames: u64,
    pub encoded_duration_ms: u64,
    pub trim: Option<Trim>,
    /// Gapless duration when trim is present, otherwise encoded duration.
    pub duration_ms: u64,
    /// Mean header bitrate, excluding the optional Xing/Info frame.
    pub bit_rate_bps: u64,
    pub cbr_frames: bool,
}

// Xing flags select the fields before the 36-byte LAME extension. Only trust
// a tagged stream when the declared audio frame count survives the walk.
fn xing(tag: &[u8], stream_len: usize) -> Option<(u64, Trim)> {
    let flags = u32::from_be_bytes(*tag.get(4..)?.first_chunk()?);
    if flags & !15 != 0 || flags & 1 == 0 {
        return None;
    }
    let frames = u32::from_be_bytes(*tag.get(8..)?.first_chunk()?);
    let mut offset = 12;
    if flags & 2 != 0 {
        let bytes = u32::from_be_bytes(*tag.get(offset..)?.first_chunk()?);
        if bytes as usize != stream_len {
            return None;
        }
        offset += 4;
    }
    if flags & 4 != 0 {
        offset += 100;
    }
    if flags & 8 != 0 {
        offset += 4;
    }
    let encoder = tag.get(offset..offset + 36)?;
    if !matches!(&encoder[..4], b"LAME" | b"Lavc") {
        return None;
    }
    let delay_samples = u16::from_be_bytes([encoder[21], encoder[22]]) >> 4;
    let padding_samples = u16::from_be_bytes([encoder[22] & 15, encoder[23]]);
    if delay_samples == 0xfff || padding_samples == 0xfff || delay_samples + padding_samples == 0 {
        return None;
    }
    Some((
        u64::from(frames),
        Trim {
            delay_samples,
            padding_samples,
        },
    ))
}

/// Walk contiguous frames after an optional ID3v2 tag. None means use ffprobe.
/// Payload damage and missing whole frames without a declared count can pass.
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
    let mut declared_frames = None;
    let mut trim = None;
    let mut format = None;
    let mut frames = 0u64;
    let mut total_bps = 0u64;
    let mut smallest = usize::MAX;
    let mut largest = 0;
    while !data.is_empty() {
        let &[sync, flags, rates, mode] = data.first_chunk::<4>()?;
        if sync != 0xff || flags & 0xe6 != 0xe2 || mode & 3 == 2 {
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
                let (count, gapless) = xing(&frame[offset..], initial_len)?;
                declared_frames = Some(count);
                trim = Some(gapless);
                continue;
            }
        }
        smallest = smallest.min(len);
        largest = largest.max(len);
        total_bps += u64::from(bps);
        frames += 1;
    }
    let (sample_rate, channels, samples) = format?;
    if declared_frames.is_some_and(|count| count != frames) {
        return None;
    }
    let rate = u64::from(sample_rate);
    let encoded = frames.checked_mul(u64::from(samples))?;
    let skipped = trim
        .as_ref()
        .map_or(0, |t| u64::from(t.delay_samples + t.padding_samples));
    if skipped >= encoded {
        return None;
    }
    let millis = |n: u64| Some((n.checked_mul(1000)?.checked_add(rate / 2)?) / rate);
    Some(Inspection {
        sample_rate,
        channels,
        frames,
        encoded_duration_ms: millis(encoded)?,
        duration_ms: millis(encoded - skipped)?,
        trim,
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
                encoded_duration_ms: 48,
                trim: None,
                duration_ms: 48,
                bit_rate_bps: 64000,
                cbr_frames: true,
            })
        );
        bytes.pop();
        assert_eq!(inspect(&bytes), None);
    }

    fn tagged() -> Vec<u8> {
        let mut bytes = vec![0; 192 * 5];
        for frame in bytes.as_chunks_mut::<192>().0 {
            frame[..4].copy_from_slice(&[0xff, 0xf3, 0x84, 0xc0]);
        }
        bytes[13..17].copy_from_slice(b"Xing");
        bytes[20] = 1;
        bytes[24] = 4;
        bytes[25..29].copy_from_slice(b"LAME");
        bytes[46..49].copy_from_slice(&[0x24, 0x12, 0xff]);
        bytes
    }

    #[test]
    fn trims_packed_samples_after_optional_xing_fields() {
        let result = inspect(&tagged()).unwrap();
        assert_eq!(result.encoded_duration_ms, 96);
        assert_eq!(result.duration_ms, 40);
        assert_eq!(
            result.trim,
            Some(Trim {
                delay_samples: 577,
                padding_samples: 767
            })
        );

        let fixture = include_bytes!("../../../spec/fixtures/scribe-golden/audio/ch001.mp3");
        let result = inspect(fixture).unwrap();
        assert_eq!(result.encoded_duration_ms, 7512);
        assert_eq!(result.duration_ms, 7450);
    }

    #[test]
    fn rejects_inconsistent_counts_and_unusable_trim() {
        let bytes = tagged();
        assert_eq!(inspect(&bytes[..192 * 4]), None);
        for (offset, value) in [(20, 0), (20, 17), (20, 15), (25, b'?'), (46, 0xf0)] {
            let mut bad = bytes.clone();
            bad[offset] = value;
            assert_eq!(inspect(&bad), None);
        }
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
