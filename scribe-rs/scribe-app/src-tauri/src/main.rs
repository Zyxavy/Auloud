// SPDX-License-Identifier: AGPL-3.0-or-later
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod commands;
mod model_commands;

use std::sync::Arc;

use tauri::{Manager, RunEvent};

fn main() {
    // Vite serves the webview from this origin under `tauri dev`; the helper must allow it.
    #[cfg(debug_assertions)]
    std::env::set_var("AULOUD_DEV_ORIGIN", "http://localhost:1420");
    tauri::Builder::default()
        .plugin(tauri_plugin_dialog::init())
        .invoke_handler(tauri::generate_handler![
            commands::helper_connection,
            commands::restart_helper,
            commands::quit_app,
            commands::pick_book,
            commands::send_bundle,
            commands::shell_settings,
            commands::save_shell_settings,
            commands::setup_needed,
            commands::licenses,
            model_commands::models_run,
            model_commands::models_cancel
        ])
        .setup(|app| {
            let host = commands::Host::start(app.handle().clone());
            app.manage(host);
            app.manage(model_commands::ModelTask::default());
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
