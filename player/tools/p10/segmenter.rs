// SPDX-License-Identifier: Apache-2.0
//
// P10 (#75) isolated, dependency-free Rust sentence segmentation prototype.
// Targets Android `SentenceSplitter.kt` (`BreakIterator` + post-fixes) with exact
// UTF-16 code unit boundary offsets and a flat C ABI for Android ARM JNI evaluation.

use std::slice;

const MAX_QUOTE_SENTENCES: usize = 3;

const ABI_VERSION: u32 = 1;
const ERR_INVALID_ARG: i32 = -1;
const ERR_INVALID_UTF8: i32 = -2;
const ERR_OVERFLOW: i32 = -3;

const MAX_UTF16_LEN: usize = {
    let max_slice = (isize::MAX as usize) / std::mem::size_of::<u16>();
    let max_i32 = i32::MAX as usize;
    if max_slice < max_i32 {
        max_slice
    } else {
        max_i32
    }
};
const MAX_UTF8_LEN: usize = isize::MAX as usize;

const ABBREVS: &[&[u8]] = &[
    b"mr.", b"mrs.", b"ms.", b"dr.", b"st.", b"sr.", b"jr.", b"prof.", b"rev.", b"vs.",
];

#[inline]
fn decode_utf16_at(units: &[u16], idx: usize) -> (char, usize) {
    let first = units[idx];
    if (0xD800..=0xDBFF).contains(&first) && idx + 1 < units.len() {
        let second = units[idx + 1];
        if (0xDC00..=0xDFFF).contains(&second) {
            let cp = 0x10000 + (((first as u32 - 0xD800) << 10) | (second as u32 - 0xDC00));
            if let Some(ch) = char::from_u32(cp) {
                return (ch, 2);
            }
        }
    }
    match char::from_u32(first as u32) {
        Some(ch) => (ch, 1),
        None => (char::REPLACEMENT_CHARACTER, 1),
    }
}

#[inline]
fn decode_utf16_before(units: &[u16], end: usize) -> (char, usize) {
    let last = units[end - 1];
    if (0xDC00..=0xDFFF).contains(&last) && end >= 2 {
        let prev = units[end - 2];
        if (0xD800..=0xDBFF).contains(&prev) {
            let cp = 0x10000 + (((prev as u32 - 0xD800) << 10) | (last as u32 - 0xDC00));
            if let Some(ch) = char::from_u32(cp) {
                return (ch, 2);
            }
        }
    }
    match char::from_u32(last as u32) {
        Some(ch) => (ch, 1),
        None => (char::REPLACEMENT_CHARACTER, 1),
    }
}

#[inline]
fn is_epub_space(ch: char) -> bool {
    ch.is_whitespace() || matches!(ch, '\u{001C}'..='\u{001F}')
}

#[inline]
fn is_word(ch: char) -> bool {
    ch.is_alphanumeric() || ch == '_'
}

#[inline]
fn is_aterm(ch: char) -> bool {
    matches!(ch, '.' | '\u{2024}' | '\u{FE52}' | '\u{FF0E}')
}

#[inline]
fn is_sterm(ch: char) -> bool {
    matches!(
        ch,
        '!' | '?'
            | '\u{203C}'
            | '\u{203D}'
            | '\u{2047}'
            | '\u{2048}'
            | '\u{2049}'
            | '\u{FF01}'
            | '\u{FF1F}'
    )
}

#[inline]
fn is_close(ch: char) -> bool {
    matches!(
        ch,
        '"' | '\''
            | ')'
            | ']'
            | '}'
            | '\u{201C}'
            | '\u{201D}'
            | '\u{2018}'
            | '\u{2019}'
            | '\u{00BB}'
            | '\u{203A}'
            | '\u{00AB}'
            | '\u{2039}'
            | '\u{300D}'
            | '\u{300F}'
            | '\u{FF09}'
            | '\u{3011}'
    )
}

#[inline]
fn is_scontinue(ch: char) -> bool {
    matches!(ch, ',' | '-' | ':' | ';' | '\u{2013}' | '\u{2014}')
}

#[inline]
fn is_para_sep(ch: char) -> bool {
    matches!(ch, '\n' | '\r' | '\u{0085}' | '\u{2028}' | '\u{2029}')
}

#[inline]
fn is_quote_tail(u: u16) -> bool {
    matches!(u, 0x0022 | 0x0027 | 0x201C | 0x201D | 0x2018 | 0x2019)
}

#[inline]
fn is_abbrev_anchor(ch: char) -> bool {
    is_epub_space(ch) || matches!(ch, '"' | '\'' | '(' | '[' | '{' | '\u{2018}' | '\u{201C}')
}

fn trim_gap(units: &[u16], mut start: usize, mut end: usize) -> Option<(usize, usize)> {
    while start < end {
        let (ch, len) = decode_utf16_at(units, start);
        if is_epub_space(ch) {
            start += len;
        } else {
            break;
        }
    }
    while end > start {
        let (ch, len) = decode_utf16_before(units, end);
        if is_epub_space(ch) {
            end -= len;
        } else {
            break;
        }
    }
    if start < end {
        Some((start, end))
    } else {
        None
    }
}

fn ends_with_ascii_ci(slice: &[u16], suffix: &[u8]) -> bool {
    if slice.len() < suffix.len() {
        return false;
    }
    let start = slice.len() - suffix.len();
    for (i, &b) in suffix.iter().enumerate() {
        let u = slice[start + i];
        if u > 0x7F || (u as u8).to_ascii_lowercase() != b {
            return false;
        }
    }
    true
}

fn ends_with_ellipsis(slice: &[u16]) -> bool {
    if slice.last() == Some(&0x2026) {
        return true;
    }
    slice.len() >= 3
        && slice[slice.len() - 1] == b'.' as u16
        && slice[slice.len() - 2] == b'.' as u16
        && slice[slice.len() - 3] == b'.' as u16
}

fn needs_merge(units: &[u16], start: usize, end: usize) -> bool {
    let slice = &units[start..end];
    if slice.is_empty() {
        return false;
    }
    if ends_with_ellipsis(slice) {
        return true;
    }
    if *slice.last().unwrap() != b'.' as u16 {
        return false;
    }
    if slice.len() >= 2 {
        let letter = slice[slice.len() - 2];
        if (b'A' as u16..=b'Z' as u16).contains(&letter) {
            let prefix_len = slice.len() - 2;
            if prefix_len == 0 || is_abbrev_anchor(decode_utf16_before(slice, prefix_len).0) {
                return true;
            }
        }
    }
    for &abbrev in ABBREVS {
        if ends_with_ascii_ci(slice, abbrev) {
            let prefix_len = slice.len() - abbrev.len();
            if prefix_len == 0 || is_abbrev_anchor(decode_utf16_before(slice, prefix_len).0) {
                return true;
            }
        }
    }
    false
}

fn continues_ellipsis_quote(units: &[u16], prev: (usize, usize), next: (usize, usize)) -> bool {
    let mut core_end = prev.1;
    while core_end > prev.0 && is_quote_tail(units[core_end - 1]) {
        core_end -= 1;
    }
    if core_end == prev.1 {
        return false;
    }
    if !ends_with_ellipsis(&units[prev.0..core_end]) {
        return false;
    }
    if let Some((ns, _)) = trim_gap(units, next.0, next.1) {
        let first = units[ns];
        return (b'a' as u16..=b'z' as u16).contains(&first);
    }
    false
}

/// Proposes baseline sentence boundaries tiling `[0, units.len())` using
/// UAX #29 English sentence break rules (SB4, SB6, SB7, SB8, SB8a, SB11).
fn baseline_bounds(units: &[u16]) -> Vec<(usize, usize)> {
    let mut bounds = Vec::new();
    let len = units.len();
    let mut seg_start = 0usize;
    let mut i = 0usize;

    while i < len {
        let (ch, clen) = decode_utf16_at(units, i);

        if is_para_sep(ch) {
            let mut end = i + clen;
            if ch == '\r' && end < len && units[end] == b'\n' as u16 {
                end += 1;
            }
            bounds.push((seg_start, end));
            seg_start = end;
            i = end;
            continue;
        }

        if !is_aterm(ch) && !is_sterm(ch) {
            i += clen;
            continue;
        }

        let mut last_is_aterm = is_aterm(ch);
        let mut j = i + clen;
        while j < len {
            let (c2, l2) = decode_utf16_at(units, j);
            if is_aterm(c2) {
                last_is_aterm = true;
                j += l2;
            } else if is_sterm(c2) {
                last_is_aterm = false;
                j += l2;
            } else {
                break;
            }
        }
        let after_term = j;

        if last_is_aterm && after_term < len {
            let (next_ch, _) = decode_utf16_at(units, after_term);
            if next_ch.is_numeric() || next_ch.is_alphabetic() {
                i = after_term;
                continue;
            }
        }

        while j < len {
            let (c2, l2) = decode_utf16_at(units, j);
            if is_close(c2) {
                j += l2;
            } else {
                break;
            }
        }

        while j < len {
            let (c2, l2) = decode_utf16_at(units, j);
            if is_epub_space(c2) && !is_para_sep(c2) {
                j += l2;
            } else {
                break;
            }
        }

        let mut had_para_sep = false;
        if j < len {
            let (c2, l2) = decode_utf16_at(units, j);
            if is_para_sep(c2) {
                had_para_sep = true;
                j += l2;
                if c2 == '\r' && j < len && units[j] == b'\n' as u16 {
                    j += 1;
                }
            }
        }
        let after_sp = j;

        if after_sp >= len {
            break;
        }

        let (peek, _) = decode_utf16_at(units, after_sp);

        if !had_para_sep && (is_scontinue(peek) || is_aterm(peek) || is_sterm(peek)) {
            i = after_term;
            continue;
        }

        if last_is_aterm && !had_para_sep {
            let mut k = after_sp;
            let mut suppressed = false;
            while k < len {
                let (ck, lk) = decode_utf16_at(units, k);
                if ck.is_lowercase() {
                    suppressed = true;
                    break;
                }
                if ck.is_alphabetic() || is_aterm(ck) || is_sterm(ck) || is_para_sep(ck) {
                    break;
                }
                k += lk;
            }
            if suppressed {
                i = after_term;
                continue;
            }
        }

        bounds.push((seg_start, after_sp));
        seg_start = after_sp;
        i = after_sp;
    }

    if seg_start < len {
        bounds.push((seg_start, len));
    }
    bounds
}

fn plain_spans(units: &[u16]) -> Option<Vec<(usize, usize)>> {
    let raw_bounds = baseline_bounds(units);
    let mut located = Vec::with_capacity(raw_bounds.len());
    for (s, e) in raw_bounds {
        if let Some(span) = trim_gap(units, s, e) {
            located.push(span);
        }
    }
    if located.is_empty() {
        return None;
    }
    let mut merged: Vec<(usize, usize)> = Vec::with_capacity(located.len());
    merged.push(located[0]);
    for &(start, end) in &located[1..] {
        let prev = *merged.last().unwrap();
        if needs_merge(units, prev.0, prev.1) || continues_ellipsis_quote(units, prev, (start, end))
        {
            merged.last_mut().unwrap().1 = end;
        } else {
            merged.push((start, end));
        }
    }
    Some(merged)
}

fn quote_regions(units: &[u16]) -> Vec<(usize, usize)> {
    let mut regions = Vec::new();
    let mut straight = Vec::new();
    for (pos, &u) in units.iter().enumerate() {
        if u == 0x0022 {
            straight.push(pos);
        }
    }
    let mut idx = 0;
    while idx + 1 < straight.len() {
        regions.push((straight[idx], straight[idx + 1] + 1));
        idx += 2;
    }
    let mut depth = 0usize;
    let mut open_at = 0usize;
    for (pos, &u) in units.iter().enumerate() {
        match u {
            0x201C => {
                if depth == 0 {
                    open_at = pos;
                }
                depth += 1;
            }
            0x201D if depth > 0 => {
                depth -= 1;
                if depth == 0 {
                    regions.push((open_at, pos + 1));
                }
            }
            _ => {}
        }
    }
    regions.sort_unstable();
    regions
}

fn is_apostrophe_at(units: &[u16], pos: usize) -> bool {
    if pos == 0 || pos + 1 >= units.len() {
        return false;
    }
    let (prev, _) = decode_utf16_before(units, pos);
    let (next, _) = decode_utf16_at(units, pos + 1);
    is_word(prev) && is_word(next)
}

fn single_regions(units: &[u16]) -> Vec<(usize, usize)> {
    let mut regions = Vec::new();
    let mut straight = Vec::new();
    for (pos, &u) in units.iter().enumerate() {
        if u == 0x0027 && !is_apostrophe_at(units, pos) {
            straight.push(pos);
        }
    }
    let mut idx = 0;
    while idx + 1 < straight.len() {
        regions.push((straight[idx], straight[idx + 1] + 1));
        idx += 2;
    }
    let mut depth = 0usize;
    let mut open_at = 0usize;
    for (pos, &u) in units.iter().enumerate() {
        match u {
            0x2018 => {
                if depth == 0 {
                    open_at = pos;
                }
                depth += 1;
            }
            0x2019 => {
                if is_apostrophe_at(units, pos) {
                    continue;
                }
                if depth > 0 {
                    depth -= 1;
                    if depth == 0 {
                        regions.push((open_at, pos + 1));
                    }
                }
            }
            _ => {}
        }
    }
    regions.sort_unstable();
    regions
}

/// Computes sorted UTF-16 boundary offsets `[0, b1, ..., units.len()]` into `out`.
/// Blank paragraphs yield an empty `out`.
pub fn segment_utf16_into(units: &[u16], out: &mut Vec<u32>) {
    out.clear();
    if trim_gap(units, 0, units.len()).is_none() {
        return;
    }
    let Some(contents) = plain_spans(units) else {
        out.push(0);
        out.push(units.len() as u32);
        return;
    };

    let mut boundaries: Vec<usize> = Vec::with_capacity(contents.len() + 1);
    boundaries.push(0);
    for &(start, _) in &contents[1..] {
        boundaries.push(start);
    }
    boundaries.push(units.len());

    for (open_at, close_at) in quote_regions(units) {
        let inner = if open_at + 1 < close_at - 1 {
            plain_spans(&units[open_at + 1..close_at - 1])
        } else {
            None
        };
        match inner {
            None => boundaries.retain(|&edge| !(open_at < edge && edge < close_at)),
            Some(spans) if spans.len() <= MAX_QUOTE_SENTENCES => {
                boundaries.retain(|&edge| !(open_at < edge && edge < close_at));
            }
            Some(spans) => {
                let base = open_at + 1;
                for &(start, _) in &spans[1..] {
                    boundaries.push(base + start);
                }
            }
        }
    }

    for (open_at, close_at) in single_regions(units) {
        boundaries.retain(|&edge| !(open_at < edge && edge < close_at));
    }

    boundaries.sort_unstable();
    boundaries.dedup();
    out.extend(boundaries.into_iter().map(|b| b as u32));
}

/// Convenience helper for UTF-8 callers returning UTF-16 boundary offsets.
pub fn segment_utf8_to_utf16(text: &str) -> Vec<u32> {
    let units: Vec<u16> = text.encode_utf16().collect();
    let mut out = Vec::new();
    segment_utf16_into(&units, &mut out);
    out
}

/// Copies up to `out_cap` boundary offsets into `out` when `out` is non-null and `out_cap > 0`.
///
/// # Safety
///
/// When `!out.is_null() && out_cap > 0`, `out` must be properly aligned for `u32`,
/// valid for exclusive writes of `boundaries.len().min(out_cap)` contiguous `u32` elements
/// for the duration of the call, and must not overlap `boundaries`.
unsafe fn write_c_output(boundaries: &[u32], out: *mut u32, out_cap: usize) -> i32 {
    let Ok(count) = i32::try_from(boundaries.len()) else {
        return ERR_OVERFLOW;
    };
    if !out.is_null() && out_cap > 0 {
        let to_copy = boundaries.len().min(out_cap);
        std::ptr::copy_nonoverlapping(boundaries.as_ptr(), out, to_copy);
    }
    count
}

/// Returns the P10 C ABI version (`1`).
#[no_mangle]
pub extern "C" fn p10_abi_version() -> u32 {
    ABI_VERSION
}

/// Segments a UTF-16 paragraph into UTF-16 code unit boundary offsets `[0, ..., len]`.
///
/// Return value:
/// - `>= 0`: total number of boundary offsets (`0` for blank input, `>= 2` otherwise).
///   Writes up to `out_cap` offsets into `out_offsets` when non-null.
///   If return value exceeds `out_cap`, retry with a buffer of that size.
/// - `-1`: invalid arguments (null input with non-zero length, or null output with non-zero cap).
/// - `-3`: input length exceeds `i32::MAX` or the platform slice byte limit (`isize::MAX` bytes),
///   or boundary count exceeds `i32::MAX`.
///
/// # Safety
///
/// - When `len > 0` and `units` is non-null (and `len` does not exceed the supported limit),
///   `units` must be properly aligned for `u16` and valid for reads of `len` contiguous
///   `u16` code units within a single allocated object (at most `isize::MAX` bytes without
///   wrapping the address space), and the memory must remain valid and unmodified for the
///   entire duration of the call.
/// - Passing a null `units` with `len == 0` is safe and returns `0`; passing a null `units`
///   with `len > 0` returns `-1` without dereferencing `units`; passing `len` above the
///   platform slice or `i32::MAX` limit returns `-3` without dereferencing `units`.
/// - When `out_cap > 0` and `out_offsets` is non-null, `out_offsets` must be properly aligned
///   for `u32`, valid for exclusive writes of at least `min(required_count, out_cap)`
///   contiguous `u32` values (typically `out_cap` elements within a single allocated object)
///   for the duration of the call, and must not overlap `units`.
/// - Passing a null `out_offsets` with `out_cap == 0` is safe (size-query mode); passing a
///   null `out_offsets` with `out_cap > 0` returns `-1` without dereferencing `out_offsets`.
#[no_mangle]
pub unsafe extern "C" fn p10_segment_utf16(
    units: *const u16,
    len: usize,
    out_offsets: *mut u32,
    out_cap: usize,
) -> i32 {
    if (len > 0 && units.is_null()) || (out_cap > 0 && out_offsets.is_null()) {
        return ERR_INVALID_ARG;
    }
    if len > MAX_UTF16_LEN {
        return ERR_OVERFLOW;
    }
    let slice = if len == 0 {
        &[]
    } else {
        slice::from_raw_parts(units, len)
    };
    let mut boundaries = Vec::new();
    segment_utf16_into(slice, &mut boundaries);
    write_c_output(&boundaries, out_offsets, out_cap)
}

/// Segments a UTF-8 paragraph into UTF-16 code unit boundary offsets `[0, ..., utf16_len]`.
///
/// Same return convention as `p10_segment_utf16`, plus `-2` for invalid UTF-8.
///
/// # Safety
///
/// - When `len > 0` and `bytes` is non-null (and `len <= isize::MAX as usize`), `bytes` must
///   be valid for reads of `len` contiguous `u8` bytes within a single allocated object
///   (at most `isize::MAX` bytes without wrapping the address space), and the memory must
///   remain valid and unmodified for the entire duration of the call.
/// - Passing a null `bytes` with `len == 0` is safe and returns `0`; passing a null `bytes`
///   with `len > 0` returns `-1` without dereferencing `bytes`; passing `len > isize::MAX as usize`
///   returns `-3` without dereferencing `bytes`.
/// - When `out_cap > 0` and `out_offsets` is non-null, `out_offsets` must be properly aligned
///   for `u32`, valid for exclusive writes of at least `min(required_count, out_cap)`
///   contiguous `u32` values (typically `out_cap` elements within a single allocated object)
///   for the duration of the call, and must not overlap `bytes`.
/// - Passing a null `out_offsets` with `out_cap == 0` is safe (size-query mode); passing a
///   null `out_offsets` with `out_cap > 0` returns `-1` without dereferencing `out_offsets`.
#[no_mangle]
pub unsafe extern "C" fn p10_segment_utf8(
    bytes: *const u8,
    len: usize,
    out_offsets: *mut u32,
    out_cap: usize,
) -> i32 {
    if (len > 0 && bytes.is_null()) || (out_cap > 0 && out_offsets.is_null()) {
        return ERR_INVALID_ARG;
    }
    if len > MAX_UTF8_LEN {
        return ERR_OVERFLOW;
    }
    let slice = if len == 0 {
        &[]
    } else {
        slice::from_raw_parts(bytes, len)
    };
    let Ok(text) = std::str::from_utf8(slice) else {
        return ERR_INVALID_UTF8;
    };
    let units: Vec<u16> = text.encode_utf16().collect();
    if units.len() > MAX_UTF16_LEN {
        return ERR_OVERFLOW;
    }
    let mut boundaries = Vec::new();
    segment_utf16_into(&units, &mut boundaries);
    write_c_output(&boundaries, out_offsets, out_cap)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn split_texts(text: &str) -> Vec<String> {
        let units: Vec<u16> = text.encode_utf16().collect();
        let mut bounds = Vec::new();
        segment_utf16_into(&units, &mut bounds);
        if bounds.is_empty() {
            return Vec::new();
        }
        assert_eq!(bounds[0], 0);
        assert_eq!(*bounds.last().unwrap() as usize, units.len());
        let parts: Vec<String> = bounds
            .windows(2)
            .map(|w| String::from_utf16(&units[w[0] as usize..w[1] as usize]).unwrap())
            .collect();
        assert_eq!(parts.concat(), text, "round-trip failed for {:?}", text);
        parts
    }

    #[test]
    fn abbreviations_and_initials() {
        assert_eq!(
            split_texts("Mr. Smith went home. He slept."),
            vec!["Mr. Smith went home. ", "He slept."]
        );
        let out = split_texts("Mrs. Jones and Dr. Brown met St. Mary. They talked.");
        assert_eq!(
            out,
            vec!["Mrs. Jones and Dr. Brown met St. Mary. ", "They talked."]
        );
        let out = split_texts("J. K. Rowling arrived early. She smiled.");
        assert_eq!(out, vec!["J. K. Rowling arrived early. ", "She smiled."]);
        assert_eq!(
            split_texts("\"Dr. Smith is here.\" He smiled."),
            vec!["\"Dr. Smith is here.\" ", "He smiled."]
        );
        assert_eq!(
            split_texts("\"A. B. Smith came.\" She smiled."),
            vec!["\"A. B. Smith came.\" ", "She smiled."]
        );
        assert_eq!(
            split_texts("\u{201C}Mr. Smith went home.\u{201D} He slept."),
            vec!["\u{201C}Mr. Smith went home.\u{201D} ", "He slept."]
        );
        assert_eq!(
            split_texts("\u{201C}J. K. Rowling arrived.\u{201D} She smiled."),
            vec!["\u{201C}J. K. Rowling arrived.\u{201D} ", "She smiled."]
        );
        assert_eq!(
            split_texts("It was Ali vs. Liston. He won."),
            vec!["It was Ali vs. Liston. ", "He won."]
        );
    }

    #[test]
    fn eg_ie_follow_case_continuation() {
        assert_eq!(
            split_texts("He likes fruit, e.g. apples. She left."),
            vec!["He likes fruit, e.g. apples. ", "She left."]
        );
        assert_eq!(
            split_texts("Visit a city, e.g. Paris. Stay overnight."),
            vec!["Visit a city, e.g. ", "Paris. ", "Stay overnight."]
        );
        assert_eq!(
            split_texts("He left, i.e. he fled. She stayed."),
            vec!["He left, i.e. he fled. ", "She stayed."]
        );
        assert_eq!(
            split_texts("He left, i.e. John fled. She stayed."),
            vec!["He left, i.e. ", "John fled. ", "She stayed."]
        );
    }

    #[test]
    fn no_and_etc_exclusions() {
        assert_eq!(
            split_texts("The answer was No. He left anyway."),
            vec!["The answer was No. ", "He left anyway."]
        );
        assert_eq!(
            split_texts("He paid No. 12. She watched."),
            vec!["He paid No. ", "12. ", "She watched."]
        );
        assert_eq!(
            split_texts("He paid No. 12 dollars. She watched."),
            vec!["He paid No. 12 dollars. ", "She watched."]
        );
        assert_eq!(
            split_texts("He bought apples, pears, etc. She watched."),
            vec!["He bought apples, pears, etc. ", "She watched."]
        );
    }

    #[test]
    fn digits_and_decimals() {
        assert_eq!(
            split_texts("Score: 1. 2020 ENDED."),
            vec!["Score: 1. ", "2020 ENDED."]
        );
        assert_eq!(
            split_texts("Step 1. 2020 started slowly. Done."),
            vec!["Step 1. 2020 started slowly. ", "Done."]
        );
        assert_eq!(
            split_texts("Pi is 3.14 today. Next."),
            vec!["Pi is 3.14 today. ", "Next."]
        );
        assert_eq!(
            split_texts("Cost 3.50 USD. Paid."),
            vec!["Cost 3.50 USD. ", "Paid."]
        );
        assert_eq!(
            split_texts("Ratio 0.5. 1.25. Done."),
            vec!["Ratio 0.5. ", "1.25. ", "Done."]
        );
    }

    #[test]
    fn ellipses_and_quote_continuations() {
        assert_eq!(
            split_texts("She trailed off... Then she left."),
            vec!["She trailed off... Then she left."]
        );
        assert_eq!(
            split_texts("He left... She stayed... They met."),
            vec!["He left... She stayed... They met."]
        );
        assert_eq!(
            split_texts("He waited\u{2026} and waited. Then he left."),
            vec!["He waited\u{2026} and waited. ", "Then he left."]
        );
        let text = "\"Wait...\" she whispered... and left.";
        assert_eq!(split_texts(text), vec![text]);
        assert_eq!(
            split_texts("He said \"Wait...\" Then he left."),
            vec!["He said \"Wait...\" ", "Then he left."]
        );
        assert_eq!(
            split_texts("\u{201C}Wait\u{2026}\u{201D} she sighed. He left."),
            vec!["\u{201C}Wait\u{2026}\u{201D} she sighed. ", "He left."]
        );
    }

    #[test]
    fn quotations_and_single_quotes() {
        assert_eq!(
            split_texts("He said, \"I am tired. Let us rest.\" Then they slept."),
            vec!["He said, \"I am tired. Let us rest.\" ", "Then they slept."]
        );
        assert_eq!(
            split_texts("\"One. Two. Three.\" They left."),
            vec!["\"One. Two. Three.\" ", "They left."]
        );
        assert_eq!(
            split_texts("\"One. Two. Three. Four.\" They left."),
            vec!["\"One. ", "Two. ", "Three. ", "Four.\" ", "They left."]
        );
        assert_eq!(
            split_texts("\"Unclosed quote here. It keeps going. And going.").len(),
            3
        );
        assert_eq!(
            split_texts("\"Hi. Bye.\" She waved. He bought a 5\" nail. It hurt."),
            vec![
                "\"Hi. Bye.\" ",
                "She waved. ",
                "He bought a 5\" nail. ",
                "It hurt."
            ]
        );
        assert_eq!(
            split_texts("\u{201C}I am tired. Let us rest.\u{201D} Then they slept."),
            vec![
                "\u{201C}I am tired. Let us rest.\u{201D} ",
                "Then they slept."
            ]
        );
        assert_eq!(
            split_texts("\u{201C}One. Two. Three. Four.\u{201D} They left."),
            vec![
                "\u{201C}One. ",
                "Two. ",
                "Three. ",
                "Four.\u{201D} ",
                "They left."
            ]
        );
        let nested = "\u{201C}She shouted \u{201C}stop. Wait.\u{201D} loudly. He ran.\u{201D}";
        assert_eq!(split_texts(nested), vec![nested]);
        assert_eq!(
            split_texts("'One. Two. Three. Four.' He left."),
            vec!["'One. Two. Three. Four.' ", "He left."]
        );
        assert_eq!(
            split_texts("The man's hat fell. The dog's tail wagged. He laughed.").len(),
            3
        );
        assert_eq!(
            split_texts("\u{2018}One. Two.\u{2019} He left."),
            vec!["\u{2018}One. Two.\u{2019} ", "He left."]
        );
    }

    #[test]
    fn spacing_blank_and_utf16_surrogate_offsets() {
        assert!(split_texts("").is_empty());
        assert!(split_texts("   \t\n\u{00A0}  ").is_empty());
        assert_eq!(
            split_texts("  Leading space.  Double  inside.\tTabbed. Trailing.  ").len(),
            4
        );
        assert_eq!(
            split_texts("First sentence.\nSecond on new line.  Third  spaced.").len(),
            3
        );

        let text = "Hi \u{1F600}. Dr. \u{1F600} Smith ran. Done.";
        let bounds = segment_utf8_to_utf16(text);
        assert_eq!(bounds, vec![0, 7, 25, 30]);
        assert_eq!(
            split_texts(text),
            vec!["Hi \u{1F600}. ", "Dr. \u{1F600} Smith ran. ", "Done."]
        );
    }

    #[test]
    fn c_abi_contract_and_error_checks() {
        assert_eq!(p10_abi_version(), 1);

        let text = "Mr. Smith ran. He won.";
        let units: Vec<u16> = text.encode_utf16().collect();

        let needed =
            unsafe { p10_segment_utf16(units.as_ptr(), units.len(), std::ptr::null_mut(), 0) };
        assert_eq!(needed, 3);

        let mut small = [0u32; 2];
        let count = unsafe {
            p10_segment_utf16(units.as_ptr(), units.len(), small.as_mut_ptr(), small.len())
        };
        assert_eq!(count, 3);
        assert_eq!(small, [0, 15]);

        let mut full_u16 = [0u32; 8];
        let c16 = unsafe {
            p10_segment_utf16(
                units.as_ptr(),
                units.len(),
                full_u16.as_mut_ptr(),
                full_u16.len(),
            )
        };
        let mut full_u8 = [0u32; 8];
        let c8 = unsafe {
            p10_segment_utf8(
                text.as_ptr(),
                text.len(),
                full_u8.as_mut_ptr(),
                full_u8.len(),
            )
        };
        assert_eq!(c16, 3);
        assert_eq!(c8, 3);
        assert_eq!(&full_u16[..3], &[0, 15, 22]);
        assert_eq!(&full_u8[..3], &[0, 15, 22]);

        assert_eq!(
            unsafe { p10_segment_utf16(std::ptr::null(), 1, std::ptr::null_mut(), 0) },
            ERR_INVALID_ARG
        );
        assert_eq!(
            unsafe { p10_segment_utf16(units.as_ptr(), units.len(), std::ptr::null_mut(), 4) },
            ERR_INVALID_ARG
        );
        assert_eq!(
            unsafe { p10_segment_utf8(std::ptr::null(), 1, std::ptr::null_mut(), 0) },
            ERR_INVALID_ARG
        );
        assert_eq!(
            unsafe { p10_segment_utf8(text.as_ptr(), text.len(), std::ptr::null_mut(), 4) },
            ERR_INVALID_ARG
        );
        let bad_utf8 = [0xFFu8, 0xFEu8];
        assert_eq!(
            unsafe { p10_segment_utf8(bad_utf8.as_ptr(), bad_utf8.len(), std::ptr::null_mut(), 0) },
            ERR_INVALID_UTF8
        );
        assert_eq!(
            unsafe { p10_segment_utf16(std::ptr::null(), 0, std::ptr::null_mut(), 0) },
            0
        );
        assert_eq!(
            unsafe { p10_segment_utf8(std::ptr::null(), 0, std::ptr::null_mut(), 0) },
            0
        );
        assert_eq!(
            unsafe {
                p10_segment_utf16(units.as_ptr(), MAX_UTF16_LEN + 1, std::ptr::null_mut(), 0)
            },
            ERR_OVERFLOW
        );
        assert_eq!(
            unsafe {
                p10_segment_utf16(
                    units.as_ptr(),
                    (isize::MAX as usize) / std::mem::size_of::<u16>() + 1,
                    std::ptr::null_mut(),
                    0,
                )
            },
            ERR_OVERFLOW
        );
        assert_eq!(
            unsafe { p10_segment_utf8(text.as_ptr(), MAX_UTF8_LEN + 1, std::ptr::null_mut(), 0) },
            ERR_OVERFLOW
        );
    }
}
