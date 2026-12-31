// SPDX-License-Identifier: AGPL-3.0-or-later
//! Shell commands: the helper connection for the frontend. The helper
//! lifecycle is `scribe_host::helper::spawn_worker` plus the `machine`
//! transitions, driven the way the egui app does. The token lives here; it
//! leaves only through `helper_connection` and never into logs, events or
//! error strings.

use std::fmt;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{Receiver, Sender};
use std::sync::{Arc, Mutex};

use scribe_host::helper::{self, WorkerCmd, WorkerEvent};
use scribe_host::machine::{transition, Action, Event, State};
use scribe_host::send::{self, SendOutcome};
use scribe_host::settings::Settings;
use serde::{Deserialize, Serialize};
use tauri::{AppHandle, Emitter, Manager};
use tauri_plugin_dialog::DialogExt;

/// What the frontend sees. `token` is set only while the helper runs.
#[derive(Serialize, PartialEq)]
pub struct Connection {
    pub state: &'static str,
    pub base_url: Option<String>,
    pub token: Option<String>,
    pub detail: Option<String>,
}

// Hand-written so a stray `{:?}` cannot print the token.
impl fmt::Debug for Connection {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Connection")
            .field("state", &self.state)
            .field("base_url", &self.base_url)
            .field("token", &self.token.as_ref().map(|_| "<redacted>"))
            .field("detail", &self.detail)
            .finish()
    }
}

/// Pure shaping of a lifecycle state (no helper needed).
pub fn shape(state: &State, token: &str) -> Connection {
    let mut conn = Connection {
        state: "starting",
        base_url: None,
        token: None,
        detail: None,
    };
    match state {
        State::Starting { .. } => {}
        State::Running { base_url, .. } => {
            conn.state = "running";
            conn.base_url = Some(base_url.clone());
            conn.token = Some(token.to_owned());
        }
        State::Missing { reason } => {
            conn.state = "missing";
            conn.detail = Some(reason.clone());
        }
        State::Crashed { message } => {
            conn.state = "crashed";
            conn.detail = Some(message.clone());
        }
        State::VersionMismatch { have, want } => {
            conn.state = "version_mismatch";
            conn.detail = Some(format!("helper speaks api {have}, app needs {want}"));
        }
    }
    conn
}

/// Lifecycle event for a worker event; `None` for events this app ignores.
fn lifecycle_event(event: WorkerEvent) -> Option<(Event, Option<String>)> {
    match event {
        WorkerEvent::Connected { base_url, token } => Some((
            Event::Connected { base_url },
            Some(token.as_str().to_owned()),
        )),
        WorkerEvent::Failed { message } => Some((Event::Failed { message }, None)),
        WorkerEvent::VersionWrong { have, want } => {
            Some((Event::VersionWrong { have, want }, None))
        }
        WorkerEvent::ChildDied => Some((Event::ChildDied, None)),
        WorkerEvent::Restarting => Some((Event::Restarting, None)),
        _ => None,
    }
}

struct Shared {
    state: State,
    token: String,
    workspace: PathBuf,
}

/// Handle on the helper worker and the current lifecycle state.
pub struct Host {
    shared: Mutex<Shared>,
    commands: Sender<WorkerCmd>,
    stop: Arc<AtomicBool>,
}

impl Host {
    pub fn start(app: AppHandle) -> Arc<Self> {
        let settings = Settings::load();
        let workspace = settings.workspace.clone();
        let resource_dir = app.path().resource_dir().ok();
        let (commands, events, stop) = helper::spawn_worker_with_resources(settings, resource_dir);
        commands.send(WorkerCmd::Spawn).ok();
        let host = Arc::new(Host {
            shared: Mutex::new(Shared {
                state: State::Starting { attempt: 0 },
                token: String::new(),
                workspace,
            }),
            commands,
            stop,
        });
        let pump = host.clone();
        std::thread::spawn(move || pump.pump(&app, &events));
        host
    }

    pub fn connection(&self) -> Connection {
        let shared = self.shared.lock().expect("host lock");
        shape(&shared.state, &shared.token)
    }

    pub fn workspace(&self) -> PathBuf {
        self.shared.lock().expect("host lock").workspace.clone()
    }

    /// Same as the egui Retry button: only Missing, Crashed and
    /// VersionMismatch respawn; a running helper is left alone.
    pub fn restart(&self) {
        self.apply(Event::RetryRequested, None);
    }

    /// Flag first so a blocking startup wait aborts, then the worker kills
    /// the child on its way out (as the egui `on_exit` does).
    pub fn shutdown(&self) {
        self.stop.store(true, Ordering::SeqCst);
        self.commands.send(WorkerCmd::Shutdown).ok();
    }

    fn apply(&self, event: Event, token: Option<String>) -> bool {
        let mut shared = self.shared.lock().expect("host lock");
        let (state, action) = transition(&shared.state, &event);
        if action == Action::Spawn && matches!(event, Event::RetryRequested) {
            let settings = Settings::load();
            shared.workspace = settings.workspace.clone();
            self.commands.send(WorkerCmd::Configure(settings)).ok();
        }
        let changed = state != shared.state;
        shared.state = state;
        // A token never outlives its Running state.
        shared.token = match (&shared.state, token) {
            (State::Running { .. }, Some(token)) => token,
            (State::Running { .. }, None) => std::mem::take(&mut shared.token),
            _ => String::new(),
        };
        drop(shared);
        if action == Action::Spawn {
            self.commands.send(WorkerCmd::Spawn).ok();
        }
        changed
    }

    fn pump(&self, app: &AppHandle, events: &Receiver<WorkerEvent>) {
        // Ends when the worker thread drops its sender.
        for event in events {
            if let Some((event, token)) = lifecycle_event(event) {
                if self.apply(event, token) {
                    // No payload: the frontend re-reads `helper_connection`.
                    app.emit("helper-state", ()).ok();
                }
            }
        }
    }
}

fn bundle_dir(workspace: &Path, bundle: &str) -> Result<PathBuf, String> {
    let invalid = || "bundle is missing or outside the workspace".to_owned();
    let mut parts = Path::new(bundle).components();
    let (Some(Component::Normal(root)), Some(Component::Normal(name)), None) =
        (parts.next(), parts.next(), parts.next())
    else {
        return Err(invalid());
    };
    if root != "bundles" {
        return Err(invalid());
    }
    let workspace = workspace.canonicalize().map_err(|_| invalid())?;
    let bundles = workspace.join(root);
    let dir = bundles.join(name).canonicalize().map_err(|_| invalid())?;
    if dir.parent() != Some(bundles.as_path()) || !dir.join("manifest.json").is_file() {
        return Err(invalid());
    }
    Ok(dir)
}

static WIFI_SEND: Mutex<()> = Mutex::new(());
static WIFI_CANCEL: AtomicBool = AtomicBool::new(false);

#[tauri::command]
pub fn cancel_send() {
    WIFI_CANCEL.store(true, Ordering::Relaxed);
}

#[tauri::command]
pub fn tablet_address() -> String {
    Settings::tablet_address()
}

#[derive(Serialize)]
pub struct TabletReceipt {
    book_id: String,
    title: String,
    status: send::ReceiveStatus,
}

#[tauri::command]
pub async fn discover_tablets() -> Result<Vec<send::Tablet>, String> {
    tauri::async_runtime::spawn_blocking(|| {
        send::discover_tablets(std::time::Duration::from_secs(2))
    })
    .await
    .map_err(|_| "Tablet discovery stopped unexpectedly.".to_owned())?
    .map_err(|e| format!("Could not search for tablets: {e}"))
}

#[tauri::command]
pub async fn send_bundle(
    host: tauri::State<'_, Arc<Host>>,
    bundle: String,
    expected_id: String,
    address: String,
    code: String,
    progress: tauri::ipc::Channel<String>,
) -> Result<TabletReceipt, String> {
    let workspace = host.workspace();
    tauri::async_runtime::spawn_blocking(move || {
        let _send = WIFI_SEND
            .try_lock()
            .map_err(|_| "A Wi-Fi send is already in progress")?;
        WIFI_CANCEL.store(false, Ordering::Relaxed);
        let dir = bundle_dir(&workspace, &bundle)?;
        match send::send_cancellable(
            &dir,
            &address,
            send::DEFAULT_PORT,
            &code,
            &WIFI_CANCEL,
            |phase| {
                progress.send(phase).ok();
            },
        ) {
            SendOutcome::Sent {
                book_id,
                title,
                status,
            } => {
                if book_id != expected_id {
                    return Err("The tablet reported a different audiobook.".to_owned());
                }
                if !address.contains(&code) {
                    let _ = Settings::remember_tablet(&address);
                }
                Ok(TabletReceipt {
                    book_id,
                    title,
                    status,
                })
            }
            SendOutcome::Failed(message) => Err(message),
        }
    })
    .await
    .map_err(|_| "Wi-Fi send could not finish".to_owned())?
}

#[tauri::command]
pub fn helper_connection(host: tauri::State<'_, Arc<Host>>) -> Connection {
    host.connection()
}

/// Quit after the frontend's guard (it asks first when jobs are live). Exit runs the host shutdown.
#[tauri::command]
pub fn quit_app(app: AppHandle) {
    app.exit(0);
}

#[tauri::command]
pub fn restart_helper(host: tauri::State<'_, Arc<Host>>) {
    host.restart();
}

#[tauri::command]
pub async fn restart_gpu_helper(host: tauri::State<'_, Arc<Host>>) -> Result<(), String> {
    let (reply, result) = std::sync::mpsc::channel();
    host.commands
        .send(WorkerCmd::Restart(reply))
        .map_err(|_| "The helper worker is unavailable".to_owned())?;
    tauri::async_runtime::spawn_blocking(move || {
        result
            .recv()
            .map_err(|_| "The helper worker stopped".to_owned())?
    })
    .await
    .map_err(|_| "Could not restart the helper".to_owned())?
}

#[derive(Deserialize, Serialize)]
pub struct ShellSettings {
    workspace: String,
    device: String,
    helper_path: String,
}

impl ShellSettings {
    fn into_settings(self) -> Result<Settings, String> {
        let workspace = self.workspace.trim();
        let helper = self.helper_path.trim();
        if workspace.is_empty() {
            return Err("Workspace must not be empty".to_owned());
        }
        if !scribe_host::settings::DEVICES.contains(&self.device.as_str()) {
            return Err("Choose auto, cpu or cuda".to_owned());
        }
        if [workspace, helper]
            .iter()
            .any(|value| value.contains(['\r', '\n', '\0']))
        {
            return Err("Paths must be on a single line".to_owned());
        }
        Ok(Settings {
            workspace: workspace.into(),
            device: self.device,
            helper_path: (!helper.is_empty()).then(|| helper.into()),
        })
    }
}

impl From<Settings> for ShellSettings {
    fn from(settings: Settings) -> Self {
        Self {
            workspace: settings.workspace.to_string_lossy().into_owned(),
            device: settings.device,
            helper_path: settings
                .helper_path
                .map(|path| path.to_string_lossy().into_owned())
                .unwrap_or_default(),
        }
    }
}

#[tauri::command]
pub fn shell_settings() -> ShellSettings {
    Settings::load().into()
}

#[tauri::command]
pub fn save_shell_settings(input: ShellSettings) -> Result<ShellSettings, String> {
    let settings = input.into_settings()?;
    settings
        .save()
        .map_err(|err| format!("Could not save settings: {err}"))?;
    Ok(settings.into())
}

#[tauri::command]
pub fn setup_needed(host: tauri::State<'_, Arc<Host>>) -> bool {
    let dir = scribe_host::models::models_dir(&host.workspace());
    scribe_host::models::setup_needed(&dir)
}

#[derive(Serialize)]
pub struct Licenses {
    folder: String,
    texts: Vec<String>,
    documents: Vec<scribe_host::licenses::Document>,
}

#[tauri::command]
pub async fn licenses() -> Result<Licenses, String> {
    use scribe_host::licenses::{dir_for, load, texts};
    tauri::async_runtime::spawn_blocking(|| {
        let exe = std::env::current_exe().map_err(|_| "Could not locate the Scribe executable")?;
        let dir = dir_for(&exe);
        Ok(Licenses {
            folder: dir.display().to_string(),
            texts: texts(&dir),
            documents: load(&dir),
        })
    })
    .await
    .map_err(|_| "Could not read licenses".to_owned())?
}

/// Upload cap of the helper (api.md section 3); checked here so a huge file is never read.
const MAX_BOOK_BYTES: u64 = 100 * 1024 * 1024;

/// Bytes of a picked book. Only .epub and .pdf files up to `cap` are read.
/// Errors name no path.
fn read_book(path: &std::path::Path, cap: u64) -> Result<Vec<u8>, String> {
    use std::io::Read;

    let ext = path
        .extension()
        .and_then(|e| e.to_str())
        .map(str::to_ascii_lowercase);
    if !matches!(ext.as_deref(), Some("epub" | "pdf")) {
        return Err("only .epub and .pdf files can be added".to_owned());
    }
    let unreadable = || "could not read the file".to_owned();
    let meta = path.symlink_metadata().map_err(|_| unreadable())?;
    if !meta.is_file() {
        return Err("Choose a regular book file".to_owned());
    }
    if meta.len() > cap {
        return Err("file is larger than 100 MiB".to_owned());
    }
    let mut bytes = Vec::with_capacity(meta.len() as usize);
    std::fs::File::open(path)
        .and_then(|file| file.take(cap + 1).read_to_end(&mut bytes))
        .map_err(|_| unreadable())?;
    if bytes.len() as u64 > cap {
        return Err("file is larger than 100 MiB".to_owned());
    }
    Ok(bytes)
}

#[derive(Default)]
pub struct BookDrop(Mutex<Option<(PathBuf, std::time::Instant)>>);

impl BookDrop {
    pub fn receive(&self, paths: &[PathBuf]) {
        *self.0.lock().unwrap() = match paths {
            [path] => Some((path.clone(), std::time::Instant::now())),
            _ => None,
        };
    }

    fn take(&self) -> Result<PathBuf, String> {
        self.0
            .lock()
            .unwrap()
            .take()
            .filter(|(_, when)| when.elapsed().as_secs() < 5)
            .map(|(path, _)| path)
            .ok_or_else(|| "Drop one EPUB or PDF at a time".to_owned())
    }
}

fn framed_book(path: &Path) -> Result<Vec<u8>, String> {
    let name = path.file_name().and_then(|n| n.to_str()).unwrap_or("book");
    read_book(path, MAX_BOOK_BYTES).map(|bytes| frame(name, bytes))
}

/// Only a native window event can supply the path. Webview events can be forged.
#[tauri::command]
pub async fn take_dropped_book(
    pending: tauri::State<'_, BookDrop>,
) -> Result<tauri::ipc::Response, String> {
    let path = pending.take()?;
    tauri::async_runtime::spawn_blocking(move || framed_book(&path))
        .await
        .map_err(|_| "could not read the file".to_owned())?
        .map(tauri::ipc::Response::new)
}

/// Wire format of `pick_book`: 4-byte big-endian name length, the UTF-8 file
/// name, then the file bytes. Raw bytes avoid a JSON array for a 100 MiB file.
fn frame(name: &str, bytes: Vec<u8>) -> Vec<u8> {
    let mut out = Vec::with_capacity(4 + name.len() + bytes.len());
    out.extend_from_slice(&(name.len() as u32).to_be_bytes());
    out.extend_from_slice(name.as_bytes());
    out.extend_from_slice(&bytes);
    out
}

/// Opens the native picker (EPUB and PDF) and reads only the picked file.
/// An empty response means the user cancelled. The blocking pick and read
/// run off the main thread.
#[tauri::command]
pub async fn pick_book(app: AppHandle) -> Result<tauri::ipc::Response, String> {
    tauri::async_runtime::spawn_blocking(move || {
        let Some(picked) = app
            .dialog()
            .file()
            .add_filter("Books", &["epub", "pdf"])
            .blocking_pick_file()
        else {
            return Ok(Vec::new());
        };
        let path = picked
            .into_path()
            .map_err(|_| "could not read the file".to_owned())?;
        framed_book(&path)
    })
    .await
    .map_err(|_| "could not read the file".to_owned())?
    .map(tauri::ipc::Response::new)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shell_settings_trim_paths_and_allow_helper_discovery() {
        let settings = ShellSettings {
            workspace: "  books  ".to_owned(),
            device: "cpu".to_owned(),
            helper_path: " ".to_owned(),
        }
        .into_settings()
        .unwrap();
        assert_eq!(settings.workspace, Path::new("books"));
        assert_eq!(settings.device, "cpu");
        assert_eq!(settings.helper_path, None);
    }

    #[test]
    fn shell_settings_refuse_values_that_cannot_round_trip() {
        for (workspace, device, helper_path) in [
            (" ", "auto", ""),
            ("books", "gpu", ""),
            ("books\nversion=2", "auto", ""),
            ("books", "auto", "helper.exe\rworkspace=other"),
        ] {
            assert!(ShellSettings {
                workspace: workspace.to_owned(),
                device: device.to_owned(),
                helper_path: helper_path.to_owned(),
            }
            .into_settings()
            .is_err());
        }
    }

    #[test]
    fn send_source_must_be_a_bundle_in_the_workspace() {
        let root = std::env::temp_dir().join(format!("auloud-send-source-{}", std::process::id()));
        let bundle = root.join("bundles/book");
        std::fs::create_dir_all(&bundle).unwrap();
        assert!(bundle_dir(&root, "bundles/book").is_err());
        std::fs::write(bundle.join("manifest.json"), "{}").unwrap();
        assert_eq!(
            bundle_dir(&root, "bundles/book").unwrap(),
            bundle.canonicalize().unwrap()
        );
        for path in [
            "bundles",
            "bundles/../book",
            "elsewhere/book",
            "bundles/book/text",
        ] {
            assert!(bundle_dir(&root, path).is_err(), "{path}");
        }
        assert!(bundle_dir(&root, bundle.to_str().unwrap()).is_err());
        std::fs::remove_dir_all(&root).ok();
    }

    #[test]
    fn frame_puts_the_name_before_the_bytes() {
        let out = frame("a.pdf", b"xyz".to_vec());
        assert_eq!(&out[..4], &[0, 0, 0, 5]);
        assert_eq!(&out[4..9], b"a.pdf");
        assert_eq!(&out[9..], b"xyz");
    }

    #[test]
    fn a_native_drop_authorizes_one_read_of_one_path() {
        let pending = BookDrop::default();
        assert!(pending.take().is_err());
        let path = PathBuf::from("a.pdf");
        pending.receive(std::slice::from_ref(&path));
        assert_eq!(pending.take().unwrap(), path);
        assert!(pending.take().is_err());
        pending.receive(&[path.clone(), path]);
        assert!(pending.take().is_err());
    }

    #[test]
    fn read_book_accepts_only_book_files() {
        let dir = std::env::temp_dir().join(format!("auloud-readbook-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let epub = dir.join("a.EPUB");
        std::fs::write(&epub, b"bytes").unwrap();
        let txt = dir.join("notes.txt");
        std::fs::write(&txt, b"secret").unwrap();
        let bare = dir.join("noext");
        std::fs::write(&bare, b"x").unwrap();
        assert_eq!(read_book(&epub, 100).unwrap(), b"bytes");
        assert!(read_book(&txt, 100).is_err());
        assert!(read_book(&bare, 100).is_err());
        assert!(read_book(&dir.join("missing.pdf"), 100).is_err());
        // Oversize is refused before reading.
        let err = read_book(&epub, 4).unwrap_err();
        assert!(!err.contains("auloud-readbook"), "{err}");
        assert!(read_book(&epub, 5).is_ok());
        let folder = dir.join("folder.pdf");
        std::fs::create_dir_all(&folder).unwrap();
        assert!(framed_book(&folder).is_err());
        let large = dir.join("large.pdf");
        std::fs::File::create(&large)
            .unwrap()
            .set_len(MAX_BOOK_BYTES + 1)
            .unwrap();
        assert!(framed_book(&large).is_err());
        std::fs::remove_dir_all(&dir).ok();
    }

    fn running() -> State {
        State::Running {
            base_url: "http://127.0.0.1:8137".to_owned(),
            restarts: 0,
        }
    }

    #[test]
    fn running_carries_origin_and_token() {
        let conn = shape(&running(), "abc");
        assert_eq!(conn.state, "running");
        assert_eq!(conn.base_url.as_deref(), Some("http://127.0.0.1:8137"));
        assert_eq!(conn.token.as_deref(), Some("abc"));
    }

    #[test]
    fn other_states_never_carry_a_token() {
        let states = [
            State::Starting { attempt: 1 },
            State::Missing {
                reason: "no helper".to_owned(),
            },
            State::Crashed {
                message: "died".to_owned(),
            },
            State::VersionMismatch { have: 2, want: 1 },
        ];
        let names = ["starting", "missing", "crashed", "version_mismatch"];
        for (state, name) in states.iter().zip(names) {
            let conn = shape(state, "secret");
            assert_eq!(conn.state, name);
            assert!(conn.token.is_none() && conn.base_url.is_none());
        }
        assert_eq!(
            shape(&states[3], "secret").detail.as_deref(),
            Some("helper speaks api 2, app needs 1")
        );
    }

    #[test]
    fn debug_output_hides_the_token() {
        let conn = shape(&running(), "secret");
        assert!(!format!("{conn:?}").contains("secret"));
    }

    #[test]
    fn worker_events_map_to_lifecycle_events() {
        assert!(lifecycle_event(WorkerEvent::ChildDied).is_some());
        assert!(lifecycle_event(WorkerEvent::BooksFailed {
            message: String::new()
        })
        .is_none());
        let (event, _) = lifecycle_event(WorkerEvent::Failed {
            message: "x".to_owned(),
        })
        .unwrap();
        assert_eq!(
            event,
            Event::Failed {
                message: "x".to_owned()
            }
        );
    }
}
