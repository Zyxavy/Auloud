// SPDX-License-Identifier: AGPL-3.0-or-later
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod commands;

use std::sync::Arc;

use tauri::{Manager, RunEvent};

fn main() {
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .invoke_handler(tauri::generate_handler![
            commands::helper_connection,
            commands::restart_helper,
            commands::pick_book
        ])
        .setup(|app| {
            let host = commands::Host::start(app.handle().clone());
            app.manage(host);
            Ok(())
        })
        .build(tauri::generate_context!())
        .expect("auloud scribe builds")
        .run(|app, event| {
            if let RunEvent::Exit = event {
                if let Some(host) = app.try_state::<Arc<commands::Host>>() {
                    host.shutdown();
                }
            }
        });
}
