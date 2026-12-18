// SPDX-License-Identifier: AGPL-3.0-or-later
//! Pure bundle checks. The callers own file access and diagnostics.

pub mod mp3;

pub const V1: [&str; 3] = ["1.0", "1.1", "1.2"];
pub const VERSIONS: [&str; 4] = [V1[0], V1[1], V1[2], "2.0"];
pub const FORMATS: [&str; 2] = ["mp3", "m4a"];
pub const SPEAKERS: [&str; 2] = ["narrator", "dialogue"];
pub const STATES: [&str; 3] = ["none", "partial", "complete"];

/// Empty books fail a separate chapter-count rule. Preserve both vacuous cases.
pub fn allowed_states(rendered: bool, unrendered: bool) -> &'static [&'static str] {
    match (rendered, unrendered) {
        (false, false) => &["none", "complete"],
        (false, true) => &["none"],
        (true, false) => &["complete"],
        (true, true) => &["partial"],
    }
}
