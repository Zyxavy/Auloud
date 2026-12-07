// SPDX-License-Identifier: AGPL-3.0-or-later
//! Shell jobs shared by the egui app and the Tauri app: helper lifecycle,
//! lifecycle state machine, model downloads, tablet send, app settings.

pub mod helper;
pub mod licenses;
pub mod machine;
pub mod models;
pub mod send;
pub mod settings;
