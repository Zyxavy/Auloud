// SPDX-License-Identifier: AGPL-3.0-or-later
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod commands;
mod model_commands;
#[cfg(windows)]
mod uninstall;

use std::sync::Arc;

use tauri::{Manager, RunEvent};

fn main() {
    #[cfg(windows)]
    if let Some(code) = uninstall::run_if_requested() {
        std::process::exit(code);
    }
    // Vite serves the webview from this origin under `tauri dev`; the helper must allow it.
    #[cfg(debug_assertions)]
    std::env::set_var("AULOUD_DEV_ORIGIN", "http://localhost:1420");
    tauri::Builder::default()
        .manage(commands::BookDrop::default())
        .on_window_event(|window, event| {
            if let tauri::WindowEvent::DragDrop(tauri::DragDropEvent::Drop { paths, .. }) = event {
                window.state::<commands::BookDrop>().receive(paths);
            }
        })
        .plugin(tauri_plugin_dialog::init())
        .invoke_handler(tauri::generate_handler![
            commands::helper_connection,
            commands::restart_helper,
            commands::restart_gpu_helper,
            commands::quit_app,
            commands::pick_book,
            commands::take_dropped_book,
            commands::discover_tablets,
            commands::send_bundle,
            commands::cancel_send,
            commands::tablet_address,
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
