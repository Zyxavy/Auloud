// SPDX-License-Identifier: AGPL-3.0-or-later
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use scribe_host::models::{self, FileState, ModelOp, Settlement, PAIR};
use serde::{Deserialize, Serialize};
use tauri::{ipc::Channel, AppHandle, State};
use tauri_plugin_dialog::DialogExt;

use crate::commands::Host;

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "snake_case")]
pub enum Request {
    Verify,
    DownloadMissing,
    Download { index: usize },
    Sideload { index: usize },
    Delete { index: usize },
}

struct ActiveTask {
    download: bool,
    cancel: Arc<AtomicBool>,
}

#[derive(Default)]
pub struct ModelTask(Mutex<Option<ActiveTask>>);

#[derive(Serialize)]
pub struct ModelProgress {
    downloaded: u64,
    total: Option<u64>,
}

#[derive(Serialize)]
struct ModelFile {
    name: &'static str,
    size: u64,
    #[serde(flatten)]
    status: ModelStatus,
}

#[derive(Serialize)]
#[serde(tag = "status", rename_all = "snake_case")]
enum ModelStatus {
    Missing,
    Pinned,
    Unpinned { actual_size: u64 },
}

#[derive(Serialize)]
pub struct ModelReport {
    folder: String,
    license: &'static str,
    files: Vec<ModelFile>,
    note: String,
    error: Option<String>,
}

fn report(dir: &Path, outcome: Settlement) -> ModelReport {
    let files = PAIR
        .iter()
        .zip(outcome.states)
        .map(|(pin, state)| ModelFile {
            name: pin.name,
            size: pin.size,
            status: match state {
                FileState::Missing => ModelStatus::Missing,
                FileState::Pinned => ModelStatus::Pinned,
                FileState::Unpinned { size } => ModelStatus::Unpinned { actual_size: size },
            },
        })
        .collect();
    ModelReport {
        folder: dir.display().to_string(),
        license: models::LICENSE_LINE,
        files,
        note: outcome.note,
        error: outcome.error,
    }
}

fn model_dir(workspace: &Path) -> Result<PathBuf, String> {
    let workspace = workspace
        .canonicalize()
        .map_err(|err| format!("cannot access workspace: {err}"))?;
    let dir = models::models_dir(&workspace);
    match dir.symlink_metadata() {
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => Ok(dir),
        Ok(meta) if meta.is_dir() && dir.canonicalize().ok().as_ref() == Some(&dir) => Ok(dir),
        _ => Err("Models must be a real folder inside the workspace".to_owned()),
    }
}

#[tauri::command]
pub async fn models_run(
    app: AppHandle,
    host: State<'_, Arc<Host>>,
    task: State<'_, ModelTask>,
    request: Request,
    progress: Channel<ModelProgress>,
) -> Result<Option<ModelReport>, String> {
    let download = matches!(request, Request::Download { .. } | Request::DownloadMissing);
    let cancel = Arc::new(AtomicBool::new(false));
    {
        let mut slot = task.0.lock().expect("model task lock");
        if slot.is_some() {
            return Err("A model operation is already running".to_owned());
        }
        *slot = Some(ActiveTask {
            download,
            cancel: cancel.clone(),
        });
    }
    let workspace = host.workspace();
    let result = tauri::async_runtime::spawn_blocking(move || {
        let dir = model_dir(&workspace)?;
        let op = match request {
            Request::Verify => ModelOp::Refresh,
            Request::DownloadMissing => ModelOp::DownloadMissing,
            Request::Download { index } => ModelOp::Download(index),
            Request::Delete { index } => ModelOp::Delete(index),
            Request::Sideload { index } => {
                let pin = PAIR.get(index).ok_or("unknown model file")?;
                let extension = pin.name.rsplit_once('.').expect("pinned file extension").1;
                let Some(file) = app
                    .dialog()
                    .file()
                    .add_filter("Model file", &[extension])
                    .blocking_pick_file()
                else {
                    return Ok(None);
                };
                ModelOp::Sideload(
                    index,
                    file.into_path().map_err(|_| "pick a local model file")?,
                )
            }
        };
        let mut last_update = Instant::now() - Duration::from_millis(100);
        let outcome = models::run_op(&dir, op, &cancel, |downloaded, total| {
            if last_update.elapsed() >= Duration::from_millis(100) || total == Some(downloaded) {
                progress.send(ModelProgress { downloaded, total }).ok();
                last_update = Instant::now();
            }
        });
        Ok(Some(report(&models::models_dir(&workspace), outcome)))
    })
    .await;
    *task.0.lock().expect("model task lock") = None;
    result.map_err(|_| "Model operation could not finish".to_owned())?
}

#[tauri::command]
pub fn models_cancel(task: State<'_, ModelTask>) {
    if let Some(active) = task.0.lock().expect("model task lock").as_ref() {
        if active.download {
            active.cancel.store(true, Ordering::Relaxed);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn model_dir_is_fixed_and_refuses_a_file_in_its_place() {
        let root = std::env::temp_dir().join(format!("auloud-model-root-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let expected = root.canonicalize().unwrap().join("models");
        assert_eq!(model_dir(&root).unwrap(), expected);
        std::fs::write(&expected, "not a folder").unwrap();
        assert!(model_dir(&root).is_err());
        std::fs::remove_dir_all(root).ok();
    }

    #[test]
    fn report_uses_the_pinned_names_and_reports_actual_unpinned_size() {
        let result = report(
            Path::new("models"),
            Settlement {
                states: vec![FileState::Pinned, FileState::Unpinned { size: 25 }],
                note: String::new(),
                error: None,
            },
        );
        assert_eq!(result.files[0].name, PAIR[0].name);
        assert!(matches!(result.files[0].status, ModelStatus::Pinned));
        assert!(matches!(
            result.files[1].status,
            ModelStatus::Unpinned { actual_size: 25 }
        ));
    }
}
