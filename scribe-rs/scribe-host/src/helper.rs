// SPDX-License-Identifier: AGPL-3.0-or-later
//! Helper process worker (Slice 17 AP1): resolve, spawn, verify, watch.
//!
//! One worker thread owns the child process end to end; the UI thread only
//! sends [`WorkerCmd`] and drains [`WorkerEvent`]. Blocking client calls run
//! here, never on the UI thread. The token travels by environment (never
//! argv, never logs).

use std::collections::HashMap;
use std::io::{BufRead, BufReader};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::Arc;
use std::time::{Duration, Instant};

use crate::settings::Settings;

/// Quotes page size (the server default; one value everywhere).
pub const QUOTES_PER_PAGE: u64 = 100;

/// Ready-line wait per spawn.
const READY_TIMEOUT: Duration = Duration::from_secs(120);
/// Death-watch poll interval.
const WATCH_POLL: Duration = Duration::from_millis(500);
/// Token header name (matches the helper).
const TOKEN_ENV: &str = "AULOUD_HELPER_TOKEN";

/// Spawn argv (token excluded: it travels by environment).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ResolvedCommand {
    /// Helper exe (or interpreter for the embedded layout).
    pub program: PathBuf,
    /// Arguments (`helper --workspace DIR --port 0`, plus `-m scribe` for
    /// interpreter layouts).
    pub args: Vec<String>,
    /// Working directory override. Set only for the dev-tree fallback:
    /// `python -m scribe` resolves the working tree only from the repo
    /// root (anywhere else it finds the stale installed copy, which lacks
    /// new routes and fails version checks with a confusing 404).
    pub work_dir: Option<PathBuf>,
    /// Installer's ffmpeg and ffprobe directory, prepended to the child's PATH.
    pub bundled_tools: Option<PathBuf>,
}

/// Resolve the helper command: explicit setting, bundled layouts (the
/// `run_gate.ps1` layout), then the dev venv by walking up from the exe.
pub fn resolve_command(settings: &Settings, exe_dir: &Path) -> Result<ResolvedCommand, String> {
    resolve_command_with_resources(settings, exe_dir, None)
}

fn resolve_command_with_resources(
    settings: &Settings,
    exe_dir: &Path,
    resource_dir: Option<&Path>,
) -> Result<ResolvedCommand, String> {
    if let Some(path) = &settings.helper_path {
        if !path.is_file() {
            return Err(format!(
                "helper path is not a file: {} (fix it in Settings)",
                path.display()
            ));
        }
        return Ok(command_for(path));
    }
    if let Some(resource_dir) = resource_dir {
        let helper = resource_dir.join("helper");
        let python = helper.join("python").join(exe_python());
        if python.is_file() {
            let mut resolved = command_for(&python);
            resolved.bundled_tools = Some(helper.join("ffmpeg"));
            return Ok(resolved);
        }
    }
    let bundled = [
        exe_dir
            .join("helper")
            .join("embedded")
            .join("python")
            .join(exe_python()),
        exe_dir
            .join("helper")
            .join("frozen")
            .join("scribe-helper")
            .join(exe_helper()),
    ];
    for candidate in &bundled {
        if candidate.is_file() {
            return Ok(command_for(candidate));
        }
    }
    let mut anchor = exe_dir.to_path_buf();
    for _ in 0..5 {
        let venv_python = anchor.join("scribe").join(".venv").join(exe_scripts());
        let venv_python = venv_python.join(exe_python());
        if venv_python.is_file() {
            let mut resolved = command_for(&venv_python);
            // The namespace package resolves the working tree only here.
            resolved.work_dir = Some(anchor.clone());
            return Ok(resolved);
        }
        if !anchor.pop() {
            break;
        }
    }
    Err(
        "no helper found: set a helper path in Settings (an installed \
         bundle, or the dev tree)"
            .to_owned(),
    )
}

/// Build argv for one exe: interpreters re-enter via `-m scribe` (same
/// stem rule the live client test uses), frozen exes are the CLI already.
fn command_for(exe: &Path) -> ResolvedCommand {
    let is_python = exe
        .file_stem()
        .is_some_and(|stem| stem.eq_ignore_ascii_case("python"));
    let mut args = Vec::new();
    if is_python {
        args.push("-m".to_owned());
        args.push("scribe".to_owned());
    }
    args.push("helper".to_owned());
    ResolvedCommand {
        program: exe.to_path_buf(),
        args,
        work_dir: None,
        bundled_tools: None,
    }
}

#[cfg(windows)]
fn exe_python() -> &'static str {
    "python.exe"
}

#[cfg(not(windows))]
fn exe_python() -> &'static str {
    "python"
}

#[cfg(windows)]
fn exe_helper() -> &'static str {
    "scribe-helper.exe"
}

#[cfg(not(windows))]
fn exe_helper() -> &'static str {
    "scribe-helper"
}

#[cfg(windows)]
fn exe_scripts() -> &'static str {
    "Scripts"
}

#[cfg(not(windows))]
fn exe_scripts() -> &'static str {
    "bin"
}

/// Per-run token: 128 bits, hex. Each half hashes a tag under a fresh
/// `RandomState` (OS-seeded keys), so no pid or clock input is guessable.
/// Loopback-only and passed by environment so it never shows in argv or logs.
pub fn generate_token() -> String {
    use std::collections::hash_map::RandomState;
    use std::hash::{BuildHasher, Hasher};
    let half = |tag: u8| {
        let mut hasher = RandomState::new().build_hasher();
        hasher.write_u8(tag);
        hasher.finish()
    };
    format!("{:016x}{:016x}", half(0), half(1))
}

/// Port from a ready line (`{"ready": true, "port": 8137, ...}`); `None`
/// for log noise (including `"ready": false`). Hand-parsed (four fields
/// would not justify a JSON dep); the unit test pins the shapes.
pub fn parse_ready_port(line: &str) -> Option<u16> {
    if !line.contains("\"ready\": true") && !line.contains("\"ready\":true") {
        return None;
    }
    let start = line.find("\"port\"")?;
    let digits = line[start..]
        .chars()
        .skip_while(|c| !c.is_ascii_digit())
        .take_while(|c| c.is_ascii_digit())
        .collect::<String>();
    digits.parse().ok()
}

/// Commands the UI sends the worker.
#[derive(Debug)]
pub enum WorkerCmd {
    /// Resolve + spawn + verify (ignored while a child lives).
    Spawn,
    /// Stop an idle helper and ask the shell to spawn it with fresh imports.
    Restart(Sender<Result<(), String>>),
    /// Settings to use for the next spawn, leaving a running helper alone.
    Configure(Settings),
    /// Kill the child (if any) and stop the thread.
    Shutdown,
    /// Refresh the book list (needs a verified helper; ignored before).
    RefreshBooks,
    /// Select a book for the detail stepper (fetches immediately).
    SelectBook {
        /// UUIDv5 book id.
        book_id: String,
    },
    /// Upload a picked book file (queues its draft job server-side).
    Upload {
        /// Any readable local file (the helper places the workspace copy).
        path: PathBuf,
    },
    /// Cancel one job by id (draft cancel lives here until the tray).
    CancelJob {
        /// Job id from the jobs feed.
        job_id: String,
    },
    /// Pause a running job (graceful: sentence boundary, cache kept).
    PauseJob {
        /// Job id from the jobs feed.
        job_id: String,
    },
    /// Resume a resumable job (paused, interrupted, failed, cancelled).
    ResumeJob {
        /// Job id from the jobs feed.
        job_id: String,
    },
    /// Preflight a render (pure: counts, estimate, page resolution).
    PlanRender {
        /// UUIDv5 book id.
        book_id: String,
        /// Chapters/pages/device selection.
        selection: scribe_client::Selection,
    },
    /// Queue a detached build job (survives app exit).
    QueueBuild {
        /// UUIDv5 book id.
        book_id: String,
        /// Chapters/pages/device selection.
        selection: scribe_client::Selection,
    },
    /// Read the helper's persisted settings (keep-awake toggle state).
    RefreshSettings,
    /// Persist the keep-awake toggle helper-side.
    SetKeepAwake {
        /// Hold `SetThreadExecutionState` while any job runs.
        keep_awake: bool,
    },
    /// Load the cast table for a book (stats, minor, guard mtime).
    RefreshCast {
        /// UUIDv5 book id.
        book_id: String,
    },
    /// Load one quotes page (low-confidence default, reading order).
    RefreshQuotes {
        /// UUIDv5 book id.
        book_id: String,
        /// `all | low`.
        confidence: String,
        /// 1-based page.
        page: u64,
    },
    /// Load the read-only cast report.
    RefreshReport {
        /// UUIDv5 book id.
        book_id: String,
    },
    /// Run bundle validation inline (read-only, no job).
    Validate {
        /// UUIDv5 book id.
        book_id: String,
    },
    /// Load the voice list for an engine (dropdowns + voices screen).
    RefreshVoices {
        /// Engine id (`kokoro | piper`).
        engine: String,
    },
    /// Fetch an audition clip (cached bytes, else its sample job).
    PlayVoice {
        /// Engine id for seeding when uncached.
        engine: String,
        /// Voice id.
        name: String,
    },
    /// Apply cast PATCH ops atomically (voice, speed, first-person).
    PatchCast {
        /// UUIDv5 book id.
        book_id: String,
        /// Op list (`cast_op_*` shapes).
        ops: serde_json::Value,
        /// Guard mtime from the last cast load.
        mtime: f64,
    },
    /// Remove a book (server owns every trace; the helper cancels live
    /// jobs first and 404s when nothing matched).
    DeleteBook {
        /// UUIDv5 book id.
        book_id: String,
    },
}

/// Per-run helper token; `Debug` never prints it.
#[derive(Clone)]
pub struct Token(String);

impl Token {
    /// The secret itself (header and frontend hand-off only).
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

impl std::fmt::Debug for Token {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Token(<redacted>)")
    }
}

/// Worker findings for the state machine.
#[derive(Debug)]
pub enum WorkerEvent {
    /// Verified serving helper.
    Connected {
        /// Origin the client is bound to.
        base_url: String,
        /// Token the helper was started with (for a webview client).
        token: Token,
    },
    /// An idle helper stopped for a requested restart.
    Restarting,
    /// Startup failed (message renders on the missing screen).
    Failed {
        /// Human reason.
        message: String,
    },
    /// Contract the client does not speak.
    VersionWrong {
        /// `api` integer the helper reported.
        have: u32,
        /// `api` integer this client speaks.
        want: u32,
    },
    /// A verified child died.
    ChildDied,
    /// Current book list.
    Books {
        /// Newest-first as reported (order preserved).
        books: Vec<scribe_client::BookSummary>,
    },
    /// Book list refresh failed (transient; the old list stays).
    BooksFailed {
        /// Human reason.
        message: String,
    },
    /// Upload accepted; the draft job queues server-side.
    Uploaded {
        /// UUIDv5 book id.
        book_id: String,
        /// Stored filename.
        filename: String,
    },
    /// Upload refused (shaped file + rule when the helper sent one).
    UploadFailed {
        /// Human reason.
        message: String,
    },
    /// Detail payload for the selected book (boxed: the document is big).
    Detail {
        /// Full `GET /api/books/{id}` document.
        detail: Box<scribe_client::BookDetail>,
    },
    /// Detail fetch failed (selection stays; the old stepper stays).
    DetailFailed {
        /// Human reason.
        message: String,
    },
    /// Current job list (drives draft progress; the tray owns it later).
    Jobs {
        /// Newest-first as reported (order preserved).
        jobs: Vec<scribe_client::Job>,
    },
    /// A job was cancelled.
    JobCancelled {
        /// Cancelled job id.
        job_id: String,
    },
    /// Cancel refused (shaped file + rule when the helper sent one).
    JobCancelFailed {
        /// Human reason.
        message: String,
    },
    /// A job was paused.
    JobPaused {
        /// Paused job id.
        job_id: String,
    },
    /// A job was resumed.
    JobResumed {
        /// Resumed job id.
        job_id: String,
    },
    /// Pause/resume refused (shaped file + rule when the helper sent one).
    JobActionFailed {
        /// Human reason.
        message: String,
    },
    /// Preflight answer for the render panel.
    Preflight {
        /// Book the plan covers.
        book_id: String,
        /// Counts, estimate, page resolution, range notice.
        plan: Box<scribe_client::PlanResult>,
    },
    /// A build job was queued (the tray owns it from here).
    BuildQueued {
        /// Queued job id.
        job_id: String,
        /// Book the build was queued for.
        book_id: String,
    },
    /// Helper's persisted settings (drives the keep-awake checkbox).
    HelperSettings {
        /// Keep Windows awake while a job runs.
        keep_awake: bool,
    },
    /// Plan, queue, or settings write refused (shaped when the helper
    /// sent one).
    RenderFailed {
        /// Human reason.
        message: String,
    },
    /// Cast table for the panel (stats, minor, guard mtime).
    Cast {
        /// Book the cast covers.
        book_id: String,
        /// Full `GET cast` document.
        payload: Box<scribe_client::CastPayload>,
        /// Engine voice ids for the dropdowns (best effort).
        voices: Vec<String>,
    },
    /// PATCH ops applied (the panel re-renders from the echo).
    CastPatched {
        /// Book the patch covered.
        book_id: String,
        /// Echo payload plus `affected`/`applied`.
        patch: Box<scribe_client::PatchResult>,
    },
    /// The cast changed on disk under us (stale guard mtime).
    CastConflict {
        /// Book the patch covered.
        book_id: String,
        /// Shaped message naming the conflict.
        message: String,
    },
    /// Cast load or patch refused (shaped when the helper sent one).
    CastFailed {
        /// Book the attempt covered.
        book_id: String,
        /// Human reason.
        message: String,
    },
    /// One quotes page for the override picker.
    Quotes {
        /// Book the quotes cover.
        book_id: String,
        /// Page echo with rows.
        page: Box<scribe_client::QuotesPage>,
    },
    /// Read-only cast report markdown.
    Report {
        /// Book the report covers.
        book_id: String,
        /// Raw `cast_report.md`.
        markdown: String,
    },
    /// Bundle validation document.
    Validated {
        /// Book the validation covers.
        book_id: String,
        /// Full `POST validate` document.
        result: Box<scribe_client::ValidateResult>,
    },
    /// Validation refused (shaped when the helper sent one).
    ValidateFailed {
        /// Book the attempt covered.
        book_id: String,
        /// Human reason.
        message: String,
    },
    /// Voice list for the voices screen.
    Voices {
        /// Engine the list covers.
        engine: String,
        /// Full `GET voices` document.
        response: Box<scribe_client::VoicesResponse>,
    },
    /// Audition clip bytes, ready to play.
    Wav {
        /// Voice the clip covers.
        name: String,
        /// Raw wav bytes.
        bytes: Vec<u8>,
    },
    /// Audition clip is rendering (the tray owns the job).
    SampleQueued {
        /// Sample job id.
        job_id: String,
    },
    /// Voices load, seed, or clip fetch refused.
    VoicesFailed {
        /// Human reason.
        message: String,
    },
    /// A book and its files are gone.
    Deleted {
        /// Removed book id.
        book_id: String,
    },
    /// Removal refused (nothing was deleted).
    DeleteFailed {
        /// Human reason.
        message: String,
    },
}

/// Start the worker thread (owns the child; see module docs). The returned
/// flag stops a blocking startup wait: `on_exit` sets it alongside Shutdown
/// so closing mid-spawn cannot orphan the helper.
pub fn spawn_worker(
    settings: Settings,
) -> (Sender<WorkerCmd>, Receiver<WorkerEvent>, Arc<AtomicBool>) {
    spawn_worker_with_resources(settings, None)
}

/// Start the worker with the installer's resource directory, if available.
pub fn spawn_worker_with_resources(
    settings: Settings,
    resource_dir: Option<PathBuf>,
) -> (Sender<WorkerCmd>, Receiver<WorkerEvent>, Arc<AtomicBool>) {
    let (cmd_tx, cmd_rx) = mpsc::channel();
    let (event_tx, event_rx) = mpsc::channel();
    let stop = Arc::new(AtomicBool::new(false));
    let worker_stop = stop.clone();
    std::thread::spawn(move || worker_loop(settings, resource_dir, cmd_rx, event_tx, worker_stop));
    (cmd_tx, event_rx, stop)
}

fn worker_loop(
    mut settings: Settings,
    resource_dir: Option<PathBuf>,
    commands: Receiver<WorkerCmd>,
    events: Sender<WorkerEvent>,
    stop: Arc<AtomicBool>,
) {
    let mut child: Option<Child> = None;
    let mut client: Option<scribe_client::Client> = None;
    let mut selected: Option<String> = None;
    // Audition clips by `engine/name` (tiny, immutable upstream).
    let mut wavs: HashMap<String, Vec<u8>> = HashMap::new();
    loop {
        match commands.recv_timeout(WATCH_POLL) {
            Ok(WorkerCmd::Shutdown) | Err(mpsc::RecvTimeoutError::Disconnected) => break,
            Ok(WorkerCmd::Configure(next)) if child.is_none() => settings = next,
            Ok(WorkerCmd::Configure(_)) => {}
            Ok(WorkerCmd::Restart(reply)) => {
                let result = (|| {
                    let verified = client.as_ref().ok_or("The helper is not running")?;
                    let jobs = verified.list_jobs().map_err(|err| err.to_string())?;
                    if jobs
                        .iter()
                        .any(|job| matches!(job.state.as_str(), "queued" | "running"))
                    {
                        return Err("Wait for active jobs before restarting the helper".to_owned());
                    }
                    let process = child.as_mut().ok_or("The helper is not running")?;
                    process
                        .kill()
                        .map_err(|err| format!("Could not stop the helper: {err}"))?;
                    process
                        .wait()
                        .map_err(|err| format!("Could not wait for the helper: {err}"))?;
                    Ok(())
                })();
                if result.is_ok() {
                    child = None;
                    client = None;
                    events.send(WorkerEvent::Restarting).ok();
                }
                reply.send(result).ok();
            }
            Ok(WorkerCmd::Spawn) => {
                if child.is_some() {
                    continue;
                }
                let token = generate_token();
                match spawn_verified(&settings, resource_dir.as_deref(), &token, &stop) {
                    Ok((process, verified)) => {
                        let base_url = verified.base_url().to_owned();
                        child = Some(process);
                        client = Some(verified);
                        let token = Token(token);
                        let _ = events.send(WorkerEvent::Connected { base_url, token });
                    }
                    Err(event) => {
                        let _ = events.send(event);
                    }
                }
            }
            Ok(WorkerCmd::RefreshBooks) => {
                if let Some(client) = &client {
                    match client.list_books() {
                        Ok(books) => {
                            let _ = events.send(WorkerEvent::Books { books });
                            if let Some(book_id) = &selected {
                                send_detail(client, book_id, &events);
                            }
                            if let Ok(jobs) = client.list_jobs() {
                                let _ = events.send(WorkerEvent::Jobs { jobs });
                            }
                        }
                        Err(err) => {
                            let _ = events.send(WorkerEvent::BooksFailed {
                                message: err.to_string(),
                            });
                        }
                    }
                } else {
                    // Dying window (child just cleared): say so instead of
                    // dropping the refresh silently; the next tick heals it.
                    let _ = events.send(WorkerEvent::BooksFailed {
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::SelectBook { book_id }) => {
                selected = Some(book_id.clone());
                if let Some(client) = &client {
                    send_detail(client, &book_id, &events);
                }
            }
            Ok(WorkerCmd::Upload { path }) => {
                if let Some(client) = &client {
                    match client.upload_book(&path) {
                        Ok(upload) => {
                            let _ = events.send(WorkerEvent::Uploaded {
                                book_id: upload.book_id,
                                filename: upload.filename,
                            });
                        }
                        Err(err) => {
                            let _ = events.send(WorkerEvent::UploadFailed {
                                message: err.to_string(),
                            });
                        }
                    }
                } else {
                    // Same dying window: a silent drop would leave the UI
                    // stuck on "uploading…" with nothing sent.
                    let _ = events.send(WorkerEvent::UploadFailed {
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::CancelJob { job_id }) => {
                if let Some(client) = &client {
                    match client.cancel_job(&job_id) {
                        Ok(_) => {
                            let _ = events.send(WorkerEvent::JobCancelled { job_id });
                        }
                        Err(err) => {
                            let _ = events.send(WorkerEvent::JobCancelFailed {
                                message: err.to_string(),
                            });
                        }
                    }
                } else {
                    let _ = events.send(WorkerEvent::JobCancelFailed {
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::PauseJob { job_id }) => {
                if let Some(client) = &client {
                    match client.pause_job(&job_id) {
                        Ok(_) => {
                            let _ = events.send(WorkerEvent::JobPaused { job_id });
                        }
                        Err(err) => {
                            let _ = events.send(WorkerEvent::JobActionFailed {
                                message: err.to_string(),
                            });
                        }
                    }
                } else {
                    // Same dying window as cancel: say so instead of
                    // dropping the press silently.
                    let _ = events.send(WorkerEvent::JobActionFailed {
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::ResumeJob { job_id }) => {
                if let Some(client) = &client {
                    match client.resume_job(&job_id) {
                        Ok(_) => {
                            let _ = events.send(WorkerEvent::JobResumed { job_id });
                        }
                        Err(err) => {
                            let _ = events.send(WorkerEvent::JobActionFailed {
                                message: err.to_string(),
                            });
                        }
                    }
                } else {
                    let _ = events.send(WorkerEvent::JobActionFailed {
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::PlanRender { book_id, selection }) => {
                if let Some(client) = &client {
                    match client.plan_build(&book_id, &selection) {
                        Ok(plan) => {
                            let _ = events.send(WorkerEvent::Preflight {
                                book_id,
                                plan: Box::new(plan),
                            });
                        }
                        Err(err) => {
                            let _ = events.send(WorkerEvent::RenderFailed {
                                message: err.to_string(),
                            });
                        }
                    }
                } else {
                    let _ = events.send(WorkerEvent::RenderFailed {
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::QueueBuild { book_id, selection }) => {
                if let Some(client) = &client {
                    match client.queue_build(&book_id, &selection) {
                        Ok(build) => {
                            let _ = events.send(WorkerEvent::BuildQueued {
                                job_id: build.job_id,
                                book_id,
                            });
                        }
                        Err(err) => {
                            let _ = events.send(WorkerEvent::RenderFailed {
                                message: err.to_string(),
                            });
                        }
                    }
                } else {
                    let _ = events.send(WorkerEvent::RenderFailed {
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::RefreshSettings) => {
                if let Some(client) = &client {
                    match client.settings() {
                        Ok(settings) => {
                            let _ = events.send(WorkerEvent::HelperSettings {
                                keep_awake: settings.keep_awake,
                            });
                        }
                        Err(err) => {
                            let _ = events.send(WorkerEvent::RenderFailed {
                                message: err.to_string(),
                            });
                        }
                    }
                }
            }
            Ok(WorkerCmd::SetKeepAwake { keep_awake }) => {
                if let Some(client) = &client {
                    match client.update_settings(Some(keep_awake), None) {
                        Ok(settings) => {
                            let _ = events.send(WorkerEvent::HelperSettings {
                                keep_awake: settings.keep_awake,
                            });
                        }
                        Err(err) => {
                            let _ = events.send(WorkerEvent::RenderFailed {
                                message: err.to_string(),
                            });
                        }
                    }
                } else {
                    let _ = events.send(WorkerEvent::RenderFailed {
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::RefreshCast { book_id }) => {
                if let Some(client) = &client {
                    match client.cast(&book_id) {
                        Ok(payload) => {
                            // Dropdown options are best effort: the table
                            // renders from the cast alone when this fails.
                            let voices = client
                                .voice_details("kokoro")
                                .map(|details| {
                                    details.into_iter().map(|voice| voice.name).collect()
                                })
                                .unwrap_or_default();
                            let _ = events.send(WorkerEvent::Cast {
                                book_id,
                                payload: Box::new(payload),
                                voices,
                            });
                        }
                        Err(err) => {
                            let _ = events.send(WorkerEvent::CastFailed {
                                book_id: book_id.clone(),
                                message: err.to_string(),
                            });
                        }
                    }
                } else {
                    let _ = events.send(WorkerEvent::CastFailed {
                        book_id,
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::PatchCast {
                book_id,
                ops,
                mtime,
            }) => {
                if let Some(client) = &client {
                    match client.patch_cast(&book_id, &ops, mtime) {
                        Ok(patch) => {
                            let _ = events.send(WorkerEvent::CastPatched {
                                book_id,
                                patch: Box::new(patch),
                            });
                        }
                        Err(err) => {
                            // A stale guard is a conflict, not a failure:
                            // the panel offers Reload instead of an error.
                            let message = err.to_string();
                            if matches!(&err, scribe_client::Error::Http { error, .. } if error.rule == "conflict")
                            {
                                let _ = events.send(WorkerEvent::CastConflict { book_id, message });
                            } else {
                                let _ = events.send(WorkerEvent::CastFailed {
                                    book_id: book_id.clone(),
                                    message,
                                });
                            }
                        }
                    }
                } else {
                    let _ = events.send(WorkerEvent::CastFailed {
                        book_id,
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::RefreshQuotes {
                book_id,
                confidence,
                page,
            }) => {
                if let Some(client) = &client {
                    match client.quotes(&book_id, &confidence, page, QUOTES_PER_PAGE) {
                        Ok(page) => {
                            let _ = events.send(WorkerEvent::Quotes {
                                book_id,
                                page: Box::new(page),
                            });
                        }
                        Err(err) => {
                            let _ = events.send(WorkerEvent::CastFailed {
                                book_id: book_id.clone(),
                                message: err.to_string(),
                            });
                        }
                    }
                } else {
                    let _ = events.send(WorkerEvent::CastFailed {
                        book_id,
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::RefreshReport { book_id }) => {
                if let Some(client) = &client {
                    match client.cast_report(&book_id) {
                        Ok(report) => {
                            let _ = events.send(WorkerEvent::Report {
                                book_id,
                                markdown: report.markdown,
                            });
                        }
                        Err(err) => {
                            let _ = events.send(WorkerEvent::CastFailed {
                                book_id: book_id.clone(),
                                message: err.to_string(),
                            });
                        }
                    }
                } else {
                    let _ = events.send(WorkerEvent::CastFailed {
                        book_id,
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::Validate { book_id }) => {
                if let Some(client) = &client {
                    match client.validate(&book_id) {
                        Ok(result) => {
                            let _ = events.send(WorkerEvent::Validated {
                                book_id,
                                result: Box::new(result),
                            });
                        }
                        Err(err) => {
                            let _ = events.send(WorkerEvent::ValidateFailed {
                                book_id: book_id.clone(),
                                message: err.to_string(),
                            });
                        }
                    }
                } else {
                    let _ = events.send(WorkerEvent::ValidateFailed {
                        book_id,
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::RefreshVoices { engine }) => {
                if let Some(client) = &client {
                    match client.voices(&engine) {
                        Ok(response) => {
                            let _ = events.send(WorkerEvent::Voices {
                                engine,
                                response: Box::new(response),
                            });
                        }
                        Err(err) => {
                            let _ = events.send(WorkerEvent::VoicesFailed {
                                message: err.to_string(),
                            });
                        }
                    }
                } else {
                    let _ = events.send(WorkerEvent::VoicesFailed {
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::PlayVoice { engine, name }) => {
                if let Some(client) = &client {
                    // One fetch per voice per session: clips are tiny and
                    // immutable-cached server-side, so memory stays flat.
                    let key = format!("{engine}/{name}");
                    let mut bytes = wavs.get(&key).cloned();
                    if bytes.is_none() {
                        match client.voice_wav(&name) {
                            Ok(fetched) => {
                                wavs.insert(key.clone(), fetched.clone());
                                bytes = Some(fetched);
                            }
                            Err(err) if matches!(&err, scribe_client::Error::Http { error, .. } if error.rule == "sample-missing") =>
                            {
                                // Seed the clip, then play on the next
                                // press (the tray shows the seed job).
                                let request = scribe_client::SampleRequest {
                                    voices: Some(vec![name.clone()]),
                                    regenerate: None,
                                    engine: Some(engine),
                                };
                                match client.sample_voices(&request) {
                                    Ok(sample) if sample.cached => match client.voice_wav(&name) {
                                        Ok(fetched) => {
                                            wavs.insert(key, fetched.clone());
                                            bytes = Some(fetched);
                                        }
                                        Err(err) => {
                                            let _ = events.send(WorkerEvent::VoicesFailed {
                                                message: err.to_string(),
                                            });
                                        }
                                    },
                                    Ok(sample) => {
                                        let _ = events.send(WorkerEvent::SampleQueued {
                                            job_id: sample.job_id.unwrap_or_default(),
                                        });
                                    }
                                    Err(err) => {
                                        let _ = events.send(WorkerEvent::VoicesFailed {
                                            message: err.to_string(),
                                        });
                                    }
                                }
                            }
                            Err(err) => {
                                let _ = events.send(WorkerEvent::VoicesFailed {
                                    message: err.to_string(),
                                });
                            }
                        }
                    }
                    if let Some(bytes) = bytes {
                        let _ = events.send(WorkerEvent::Wav { name, bytes });
                    }
                } else {
                    let _ = events.send(WorkerEvent::VoicesFailed {
                        message: "helper not connected".to_owned(),
                    });
                }
            }
            Ok(WorkerCmd::DeleteBook { book_id }) => {
                if client.is_none() {
                    let _ = events.send(WorkerEvent::DeleteFailed {
                        message: "helper not connected".to_owned(),
                    });
                    continue;
                }
                let client = client.as_ref().expect("checked");
                match client.delete_book(&book_id) {
                    Ok(_) => {
                        let _ = events.send(WorkerEvent::Deleted { book_id });
                    }
                    Err(err) => {
                        let _ = events.send(WorkerEvent::DeleteFailed {
                            message: err.to_string(),
                        });
                    }
                }
            }
            Err(mpsc::RecvTimeoutError::Timeout) => {}
        }
        if let Some(process) = child.as_mut() {
            match process.try_wait() {
                Ok(Some(_)) => {
                    child = None;
                    client = None;
                    let _ = events.send(WorkerEvent::ChildDied);
                }
                Ok(None) => {}
                // Unmonitorable counts as dead: the machine ignores Failed
                // while Running, which would freeze the UI in a phantom
                // Running state with no further events.
                Err(_) => {
                    child = None;
                    client = None;
                    let _ = events.send(WorkerEvent::ChildDied);
                }
            }
        }
    }
    if let Some(mut process) = child {
        process.kill().ok();
        process.wait().ok();
    }
}

/// One detail fetch (list and detail stay one refresh behind at most).
fn send_detail(client: &scribe_client::Client, book_id: &str, events: &Sender<WorkerEvent>) {
    match client.book_detail(book_id) {
        Ok(detail) => {
            let _ = events.send(WorkerEvent::Detail {
                detail: Box::new(detail),
            });
        }
        Err(err) => {
            let _ = events.send(WorkerEvent::DetailFailed {
                message: err.to_string(),
            });
        }
    }
}
/// Spawn argv tail (pure: unit-tested). Always carries our own pid so an
/// orphaned helper reaps itself instead of holding the workspace lock.
fn spawn_tail(workspace: &Path, dev_origin: Option<&str>) -> Vec<String> {
    let mut tail = vec![
        "--workspace".to_owned(),
        workspace.display().to_string(),
        "--port".to_owned(),
        "0".to_owned(),
        "--parent-pid".to_owned(),
        std::process::id().to_string(),
    ];
    // Debug builds of the Tauri shell set this so the Vite origin passes CORS.
    if let Some(origin) = dev_origin.filter(|origin| !origin.is_empty()) {
        tail.push("--dev-origin".to_owned());
        tail.push(origin.to_owned());
    }
    tail
}

fn gpu_overlay_dir() -> Result<PathBuf, String> {
    #[cfg(windows)]
    let base = std::env::var_os("LOCALAPPDATA")
        .map(PathBuf::from)
        .or_else(|| {
            std::env::var_os("USERPROFILE").map(|home| PathBuf::from(home).join("AppData/Local"))
        });
    #[cfg(not(windows))]
    let base = std::env::var_os("XDG_DATA_HOME")
        .map(PathBuf::from)
        .or_else(|| std::env::var_os("HOME").map(|home| PathBuf::from(home).join(".local/share")));
    base.filter(|path| path.is_absolute())
        .map(|path| path.join("Auloud").join("gpu-overlay"))
        .ok_or_else(|| "Could not locate the per-user GPU overlay directory".to_owned())
}

fn is_regular(path: &Path, directory: bool) -> bool {
    let Ok(meta) = std::fs::symlink_metadata(path) else {
        return false;
    };
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt as _;
        const REPARSE_POINT: u32 = 0x400;
        if meta.file_attributes() & REPARSE_POINT != 0 {
            return false;
        }
    }
    if directory {
        meta.is_dir()
    } else {
        meta.is_file()
    }
}

fn configure_gpu_overlay(
    command: &mut Command,
    overlay: &Path,
    workspace: &Path,
    inherited: Option<&std::ffi::OsStr>,
) -> Result<(), String> {
    command.arg("--gpu-overlay").arg(overlay);
    let site_packages = overlay.join("site-packages");
    let manifest = overlay.join("overlay-manifest.json");
    let workspace = workspace
        .canonicalize()
        .unwrap_or_else(|_| workspace.to_owned());
    let resolved_overlay = overlay
        .canonicalize()
        .unwrap_or_else(|_| overlay.to_owned());
    if workspace.starts_with(&resolved_overlay)
        || resolved_overlay.starts_with(&workspace)
        || !is_regular(overlay, true)
        || !is_regular(&site_packages, true)
        || !is_regular(&manifest, false)
        || std::fs::symlink_metadata(overlay.join(".remove-on-restart")).is_ok()
    {
        return Ok(());
    }
    let data = std::fs::read_to_string(manifest)
        .ok()
        .and_then(|text| serde_json::from_str::<serde_json::Value>(&text).ok());
    if data
        .as_ref()
        .and_then(|data| data.get("packages"))
        .and_then(|packages| packages.get("onnxruntime-gpu"))
        .and_then(|version| version.as_str())
        .is_some_and(|version| !version.is_empty())
    {
        let paths = std::iter::once(site_packages)
            .chain(inherited.into_iter().flat_map(std::env::split_paths));
        command.env(
            "PYTHONPATH",
            std::env::join_paths(paths).map_err(|err| err.to_string())?,
        );
    }
    Ok(())
}

/// Spawn + wait-ready + health + version; the child and bound client.
/// `stop` aborts a blocking startup wait (set alongside Shutdown).
fn spawn_verified(
    settings: &Settings,
    resource_dir: Option<&Path>,
    token: &str,
    stop: &AtomicBool,
) -> Result<(Child, scribe_client::Client), WorkerEvent> {
    let exe_dir = std::env::current_exe()
        .ok()
        .and_then(|exe| exe.parent().map(Path::to_path_buf))
        .unwrap_or_default();
    let resolved = resolve_command_with_resources(settings, &exe_dir, resource_dir)
        .map_err(|message| WorkerEvent::Failed { message })?;
    let workspace = settings.workspace.clone();
    std::fs::create_dir_all(&workspace).map_err(|err| WorkerEvent::Failed {
        message: format!("cannot create workspace {}: {err}", workspace.display()),
    })?;
    let mut command = Command::new(&resolved.program);
    command
        .args(&resolved.args)
        .args(spawn_tail(
            &workspace,
            std::env::var("AULOUD_DEV_ORIGIN").ok().as_deref(),
        ))
        .env(TOKEN_ENV, token)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    // No console window for the helper (the app itself is already
    // window-subsystem); piped stdio is unaffected.
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt as _;
        // CREATE_NO_WINDOW.
        command.creation_flags(0x08000000);
    }
    if let Some(work_dir) = &resolved.work_dir {
        command.current_dir(work_dir);
    }
    let overlay = gpu_overlay_dir().map_err(|message| WorkerEvent::Failed { message })?;
    configure_gpu_overlay(
        &mut command,
        &overlay,
        &workspace,
        std::env::var_os("PYTHONPATH").as_deref(),
    )
    .map_err(|message| WorkerEvent::Failed { message })?;
    if let Some(tools) = &resolved.bundled_tools {
        let inherited = std::env::var_os("PATH").unwrap_or_default();
        let path = std::env::join_paths(std::iter::once(tools.clone()).chain(
            std::env::split_paths(&inherited).filter(|directory| !directory.as_os_str().is_empty()),
        ))
        .map_err(|err| WorkerEvent::Failed {
            message: format!("cannot add bundled ffmpeg to PATH: {err}"),
        })?;
        command.env("PATH", path);
    }
    let mut process = command.spawn().map_err(|err| WorkerEvent::Failed {
        message: format!(
            "cannot start {}: {err} (fix it in Settings)",
            resolved.program.display()
        ),
    })?;
    let stdout = process.stdout.take();
    let stderr = process.stderr.take();
    let (port, stdout_rest) = match wait_ready(stdout, READY_TIMEOUT, stop) {
        Some(found) => found,
        None => {
            // Exited, silent, or shutting down before ready: distinguish
            // first so neither the wait nor the read below can block (a
            // live child is killed; an exited one keeps its code).
            let exited = process.try_wait().ok().flatten();
            if exited.is_none() {
                process.kill().ok();
            }
            let status = process.wait().ok().or(exited);
            let mut tail = String::new();
            if let Some(mut errors) = stderr {
                use std::io::Read as _;
                errors.read_to_string(&mut tail).ok();
            }
            return Err(startup_failure(
                exited.is_some(),
                status.and_then(|s| s.code()).map(|c| c as u32),
                &tail,
            ));
        }
    };
    // Ready: drain both pipes into the void from here on (a running helper
    // keeps logging; an undrained pipe would stall it once full).
    std::thread::spawn(move || {
        use std::io::Read as _;
        let mut out = stdout_rest;
        let mut chunk = [0_u8; 8192];
        while out.read(&mut chunk).is_ok_and(|n| n > 0) {}
    });
    if let Some(mut errors) = stderr {
        std::thread::spawn(move || {
            use std::io::Read as _;
            let mut chunk = [0_u8; 8192];
            while errors.read(&mut chunk).is_ok_and(|n| n > 0) {}
        });
    }
    let base_url = format!("http://127.0.0.1:{port}");
    let client = match scribe_client::Client::new(&base_url, token) {
        Ok(client) => client,
        Err(err) => {
            process.kill().ok();
            process.wait().ok();
            return Err(WorkerEvent::Failed {
                message: format!("cannot bind {base_url}: {err}"),
            });
        }
    };
    // The ready line can be printed just before the socket accepts (and a
    // loaded machine delays the first response), so retry briefly instead
    // of failing a healthy child on one instantaneous probe.
    let healthy = retry_until(
        HEALTH_READY_TIMEOUT,
        || matches!(client.health(), Ok(health) if health.ok),
    );
    if !healthy {
        process.kill().ok();
        process.wait().ok();
        return Err(WorkerEvent::Failed {
            message: "helper health check failed right after ready".to_owned(),
        });
    }
    match client.ensure_compatible() {
        Ok(_) => Ok((process, client)),
        Err(scribe_client::Error::VersionMismatch { have, want }) => {
            process.kill().ok();
            process.wait().ok();
            Err(WorkerEvent::VersionWrong { have, want })
        }
        Err(err) => {
            process.kill().ok();
            process.wait().ok();
            Err(WorkerEvent::Failed {
                message: format!("version check failed: {err}"),
            })
        }
    }
}

/// How long the first health probe may retry after the ready line.
const HEALTH_READY_TIMEOUT: Duration = Duration::from_secs(10);

/// Run `attempt` until it returns true or `timeout` elapses (100 ms polls).
/// Used for the ready-to-health race, kept pure so a unit test can drive it.
fn retry_until(timeout: Duration, mut attempt: impl FnMut() -> bool) -> bool {
    let deadline = Instant::now() + timeout;
    loop {
        if attempt() {
            return true;
        }
        if Instant::now() >= deadline {
            return false;
        }
        std::thread::sleep(Duration::from_millis(100));
    }
}

/// Failure message for a spawn that never verified (pure: unit-tested).
/// The `exited` flag (not the code) distinguishes the cases: a killed child
/// still reports an exit code on Windows, so the code alone cannot tell a
/// kill from a natural exit with the same code.
fn startup_failure(exited: bool, code: Option<u32>, tail: &str) -> WorkerEvent {
    let tail = tail_chars(tail, 500);
    let mut message = match (exited, code) {
        (true, Some(code)) => format!("helper exited during startup (code {code})"),
        (true, None) => "helper exited during startup (no exit code)".to_owned(),
        (false, _) => "no ready line in 120 s (killed silent child)".to_owned(),
    };
    if tail.is_empty() {
        message.push_str("; see helper.log in the workspace");
    } else {
        message.push_str(&format!(": {tail}"));
        if tail.contains("ui-lock-held") {
            message.push_str(
                ". If no Auloud window is open, that process is orphaned: \
                 stop it in Task Manager, then press Retry",
            );
        }
    }
    WorkerEvent::Failed { message }
}

/// Last `limit` chars of child output for failure messages (char-safe).
fn tail_chars(text: &str, limit: usize) -> String {
    let trimmed = text.trim();
    if trimmed.chars().count() <= limit {
        return trimmed.to_owned();
    }
    trimmed
        .chars()
        .skip(trimmed.chars().count() - limit)
        .collect()
}

/// First ready port from piped stdout, plus the reader positioned after it
/// (the caller drains the rest; an undrained pipe would stall a running
/// helper once full). `None` port means timeout, closed pipe, or shutdown.
/// The blocking read lives on its own thread so `stop` (set by `on_exit`)
/// interrupts the wait: closing mid-spawn kills the child instead of
/// orphaning it. The reader thread always ends (EOF follows the kill).
fn wait_ready(
    stdout: Option<std::process::ChildStdout>,
    timeout: Duration,
    stop: &AtomicBool,
) -> Option<(u16, BufReader<std::process::ChildStdout>)> {
    let stdout = stdout?;
    let (found_tx, found_rx) = mpsc::channel();
    std::thread::spawn(move || {
        let mut reader = BufReader::new(stdout);
        let mut line = String::new();
        loop {
            line.clear();
            match reader.read_line(&mut line) {
                Ok(0) | Err(_) => {
                    found_tx.send(None).ok();
                    break;
                }
                Ok(_) => {
                    if let Some(port) = parse_ready_port(&line) {
                        found_tx.send(Some((port, reader))).ok();
                        break;
                    }
                }
            }
        }
    });
    let start = Instant::now();
    loop {
        if stop.load(Ordering::Relaxed) {
            return None;
        }
        match found_rx.recv_timeout(Duration::from_millis(200)) {
            Ok(found) => return found,
            Err(mpsc::RecvTimeoutError::Timeout) => {
                if start.elapsed() > timeout {
                    return None;
                }
            }
            Err(mpsc::RecvTimeoutError::Disconnected) => return None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn spawn_tail_carries_parent_pid() {
        let tail = spawn_tail(Path::new("C:\\ws"), None);
        let pid = tail
            .iter()
            .position(|arg| arg == "--parent-pid")
            .expect("parent pid flag");
        assert_eq!(tail[pid + 1], std::process::id().to_string());
    }

    #[test]
    fn gpu_overlay_arg_is_always_set_and_only_ready_overlay_supplies_a_pythonpath() {
        let root = std::env::temp_dir().join(format!("scribe-host-gpu-{}", std::process::id()));
        let overlay = root.join("gpu-overlay");
        let workspace = root.join("books");
        let site = overlay.join("site-packages");
        std::fs::create_dir_all(&site).expect("overlay");
        let manifest = overlay.join("overlay-manifest.json");
        let pythonpath = |cmd: &Command| {
            cmd.get_envs()
                .find(|(key, _)| *key == "PYTHONPATH")
                .and_then(|(_, value)| value.map(std::ffi::OsStr::to_os_string))
        };
        let prepare = || {
            let mut cmd = Command::new(exe_python());
            configure_gpu_overlay(&mut cmd, &overlay, &workspace, Some(workspace.as_os_str()))
                .expect("configures GPU arguments");
            let args: Vec<_> = cmd.get_args().collect();
            assert_eq!(
                args,
                [std::ffi::OsStr::new("--gpu-overlay"), overlay.as_os_str()]
            );
            cmd
        };
        assert_eq!(pythonpath(&prepare()), None);
        std::fs::write(&manifest, "not json").expect("fixture");
        assert_eq!(pythonpath(&prepare()), None);
        std::fs::write(&manifest, r#"{"packages":{"onnxruntime-gpu":"1.29.0"}}"#).expect("fixture");
        let env = pythonpath(&prepare()).expect("GPU Python path");
        assert_eq!(
            std::env::split_paths(&env).collect::<Vec<_>>(),
            [site, workspace.clone()]
        );
        std::fs::write(overlay.join(".remove-on-restart"), "").expect("removal marker");
        assert_eq!(pythonpath(&prepare()), None);
        std::fs::remove_dir_all(root).ok();
    }

    #[test]
    fn spawn_tail_adds_dev_origin_only_when_given() {
        let plain = spawn_tail(Path::new("C:\\ws"), None);
        assert!(!plain.iter().any(|arg| arg == "--dev-origin"));
        assert!(!spawn_tail(Path::new("C:\\ws"), Some(""))
            .iter()
            .any(|a| a == "--dev-origin"));
        let tail = spawn_tail(Path::new("C:\\ws"), Some("http://localhost:1420"));
        let at = tail
            .iter()
            .position(|arg| arg == "--dev-origin")
            .expect("flag");
        assert_eq!(tail[at + 1], "http://localhost:1420");
    }

    #[test]
    fn token_is_32_hex_chars() {
        let token = generate_token();
        assert_eq!(token.len(), 32);
        assert!(token.chars().all(|c| c.is_ascii_hexdigit()));
    }

    #[test]
    fn tokens_differ_across_calls() {
        let mut seen = std::collections::HashSet::new();
        for _ in 0..1_000 {
            assert!(seen.insert(generate_token()), "duplicate token");
        }
    }

    #[test]
    fn startup_failure_names_code_tail_and_lock() {
        let locked = "UiLockError: .scribe-ui.lock: ui-lock-held: workspace is already served";
        let event = startup_failure(true, Some(1), locked);
        match event {
            WorkerEvent::Failed { message } => {
                assert!(message.contains("code 1"), "{message}");
                assert!(message.contains("ui-lock-held"), "{message}");
                assert!(message.contains("Task Manager"), "{message}");
            }
            _ => panic!("want Failed, got {event:?}"),
        }
        let event = startup_failure(false, None, "");
        match event {
            WorkerEvent::Failed { message } => {
                assert!(message.contains("killed silent child"), "{message}");
                assert!(message.contains("helper.log"), "{message}");
            }
            _ => panic!("want Failed, got {event:?}"),
        }
        // A kill still reports a code on Windows: the flag (not the code)
        // decides the message.
        let event = startup_failure(false, Some(1), "");
        match event {
            WorkerEvent::Failed { message } => {
                assert!(message.contains("killed silent child"), "{message}");
                assert!(!message.contains("exited during startup"), "{message}");
            }
            _ => panic!("want Failed, got {event:?}"),
        }
        let event = startup_failure(false, Some(1), "some output");
        match event {
            WorkerEvent::Failed { message } => {
                assert!(message.contains("some output"), "{message}");
                assert!(!message.contains("Task Manager"), "{message}");
            }
            _ => panic!("want Failed, got {event:?}"),
        }
    }

    #[test]
    fn retry_until_waits_for_a_late_success() {
        let mut calls = 0;
        let seen = retry_until(Duration::from_secs(2), || {
            calls += 1;
            calls >= 3
        });
        assert!(seen);
        assert_eq!(calls, 3);
        assert!(!retry_until(Duration::from_millis(0), || false));
    }

    #[test]
    fn ready_port_parses_and_ignores_noise() {
        assert_eq!(parse_ready_port("INFO: starting"), None);
        assert_eq!(
            parse_ready_port(r#"{"ready": true, "port": 60545, "versions": {}}"#),
            Some(60545)
        );
        assert_eq!(parse_ready_port(r#"{"ready": false, "port": 1}"#), None);
    }

    #[test]
    fn explicit_path_rules() {
        let dir =
            std::env::temp_dir().join(format!("scribe-ui-resolve-{}-explicit", std::process::id()));
        std::fs::create_dir_all(&dir).expect("dir");
        let exe = dir.join(exe_helper());
        std::fs::write(&exe, b"fake").expect("write");
        let settings = Settings {
            workspace: dir.clone(),
            device: "auto".to_owned(),
            helper_path: Some(exe.clone()),
        };
        let resolved = resolve_command(&settings, &dir).expect("resolves");
        assert_eq!(resolved.program, exe);
        assert_eq!(resolved.args, ["helper"]);
        let missing = Settings {
            helper_path: Some(dir.join("nope.exe")),
            ..settings.clone()
        };
        assert!(resolve_command(&missing, &dir).is_err());
        std::fs::remove_dir_all(&dir).ok();
    }

    #[test]
    fn python_layout_reenters_via_module() {
        let dir =
            std::env::temp_dir().join(format!("scribe-ui-resolve-{}-python", std::process::id()));
        std::fs::create_dir_all(&dir).expect("dir");
        let exe = dir.join(exe_python());
        std::fs::write(&exe, b"fake").expect("write");
        let settings = Settings {
            workspace: dir.clone(),
            device: "auto".to_owned(),
            helper_path: Some(exe),
        };
        let resolved = resolve_command(&settings, &dir).expect("resolves");
        assert_eq!(resolved.args, ["-m", "scribe", "helper"]);
        std::fs::remove_dir_all(&dir).ok();
    }

    #[test]
    fn dev_venv_found_walking_up() {
        let root =
            std::env::temp_dir().join(format!("scribe-ui-resolve-{}-venv", std::process::id()));
        let nested = root.join("a").join("b");
        let venv = root.join("scribe").join(".venv").join(exe_scripts());
        std::fs::create_dir_all(&venv).expect("dir");
        std::fs::create_dir_all(&nested).expect("dir");
        std::fs::write(venv.join(exe_python()), b"fake").expect("write");
        let settings = Settings {
            workspace: root.clone(),
            device: "auto".to_owned(),
            helper_path: None,
        };
        let resolved = resolve_command(&settings, &nested).expect("resolves");
        assert!(resolved.program.ends_with(exe_python()));
        assert_eq!(resolved.args, ["-m", "scribe", "helper"]);
        // Working tree resolves only from the repo root.
        assert_eq!(resolved.work_dir, Some(root.clone()));
        std::fs::remove_dir_all(&root).ok();
    }

    #[test]
    fn nothing_found_explains_itself() {
        let dir =
            std::env::temp_dir().join(format!("scribe-ui-resolve-{}-empty", std::process::id()));
        std::fs::create_dir_all(&dir).expect("dir");
        let settings = Settings {
            workspace: dir.clone(),
            device: "auto".to_owned(),
            helper_path: None,
        };
        let err = resolve_command(&settings, &dir).expect_err("must fail");
        assert!(err.contains("Settings"));
        std::fs::remove_dir_all(&dir).ok();
    }

    fn fake_executable(path: PathBuf) -> PathBuf {
        std::fs::create_dir_all(path.parent().expect("executable parent")).expect("dir");
        std::fs::write(&path, b"fake").expect("write");
        path
    }

    #[test]
    fn resource_helper_wins_over_portable_layout() {
        let root =
            std::env::temp_dir().join(format!("scribe-host-resources-{}", std::process::id()));
        let resources = root.join("resources");
        let exe_dir = root.join("app");
        let exe = fake_executable(resources.join("helper").join("python").join(exe_python()));
        let portable = fake_executable(exe_dir.join("helper/embedded/python").join(exe_python()));
        let settings = Settings {
            workspace: root.clone(),
            device: "auto".to_owned(),
            helper_path: None,
        };

        let resolved = resolve_command_with_resources(&settings, &exe_dir, Some(&resources))
            .expect("resource helper resolves");
        assert_eq!(resolved.program, exe);
        assert_eq!(resolved.args, ["-m", "scribe", "helper"]);
        assert_eq!(resolved.work_dir, None);
        assert_eq!(
            resolved.bundled_tools,
            Some(resources.join("helper/ffmpeg"))
        );
        let fallback = resolve_command_with_resources(&settings, &exe_dir, Some(&root))
            .expect("portable helper resolves when resources are absent");
        assert_eq!(fallback.program, portable);
        assert_eq!(fallback.bundled_tools, None);
        std::fs::remove_dir_all(&root).ok();
    }

    #[test]
    fn explicit_helper_wins_over_resources() {
        let root = std::env::temp_dir().join(format!(
            "scribe-host-resources-{}-explicit",
            std::process::id()
        ));
        let resources = root.join("resources");
        fake_executable(resources.join("helper/python").join(exe_python()));
        let explicit = fake_executable(root.join(exe_helper()));
        let mut settings = Settings {
            workspace: root.clone(),
            device: "auto".to_owned(),
            helper_path: Some(explicit.clone()),
        };

        let resolved = resolve_command_with_resources(&settings, &root, Some(&resources))
            .expect("explicit helper resolves");
        assert_eq!(resolved.program, explicit);
        assert_eq!(resolved.bundled_tools, None);
        settings.helper_path = Some(root.join("missing.exe"));
        let error = resolve_command_with_resources(&settings, &root, Some(&resources))
            .expect_err("an invalid explicit path is reported");
        assert!(error.starts_with("helper path is not a file:"));
        std::fs::remove_dir_all(&root).ok();
    }

    #[test]
    fn missing_resource_helper_preserves_the_missing_reason() {
        let root = std::env::temp_dir().join(format!(
            "scribe-host-resources-{}-empty",
            std::process::id()
        ));
        let resources = root.join("resources");
        std::fs::create_dir_all(&resources).expect("dir");
        let settings = Settings {
            workspace: root.clone(),
            device: "auto".to_owned(),
            helper_path: None,
        };

        let error = resolve_command_with_resources(&settings, &root, Some(&resources))
            .expect_err("missing helper");
        assert_eq!(
            error,
            resolve_command(&settings, &root).expect_err("missing helper")
        );
        assert!(error.starts_with("no helper found:"));
        std::fs::remove_dir_all(&root).ok();
    }
}
