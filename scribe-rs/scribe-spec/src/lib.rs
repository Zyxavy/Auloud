// SPDX-License-Identifier: AGPL-3.0-or-later
//! Pure bundle checks. The callers own file access and diagnostics.

pub mod mp3;

pub const V1: [&str; 4] = ["1.0", "1.1", "1.2", "1.3"];
pub const VERSIONS: [&str; 5] = [V1[0], V1[1], V1[2], V1[3], "2.0"];
pub const FORMATS: [&str; 3] = ["mp3", "m4a", "opus"];
pub const SPEAKERS: [&str; 2] = ["narrator", "dialogue"];
pub const STATES: [&str; 3] = ["none", "partial", "complete"];

/// Report unknown versions separately from unsupported audio formats.
pub fn allowed_formats(version: &str) -> &'static [&'static str] {
    match version {
        "1.0" | "1.1" | "1.2" => &["mp3"],
        "1.3" => &["mp3", "opus"],
        "2.0" => &["mp3", "m4a"],
        _ => &FORMATS,
    }
}

/// Empty books fail a separate chapter-count rule. Preserve both vacuous cases.
pub fn allowed_states(rendered: bool, unrendered: bool) -> &'static [&'static str] {
    match (rendered, unrendered) {
        (false, false) => &["none", "complete"],
        (false, true) => &["none"],
        (true, false) => &["complete"],
        (true, true) => &["partial"],
    }
}
