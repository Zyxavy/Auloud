use clap::Parser;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::io::{self, BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::str::FromStr;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};
use tracing_subscriber::EnvFilter;

use scribe_orchestrator::protocol::*;
use scribe_orchestrator::supervisor::Supervisor;
use scribe_orchestrator::{
    encode_frame, next_frame, run_worker, spawn_frame_reader, Batch, Progress, WorkerLink,
    BATCH_TIMEOUT, STARTUP_TIMEOUT,
};

const SUPERVISOR_POLL: Duration = Duration::from_millis(25);
const SHUTDOWN_GRACE: Duration = Duration::from_secs(2);

#[derive(Parser, Debug)]
#[command(name = "scribe-orchestrator", version)]
struct Args {
    #[arg(long)]
    manifest: String,
    #[arg(long, default_value_t = 2)]
    workers: usize,
    #[arg(long, default_value_t = 32)]
    batch_size: usize,
    /// Threads each worker uses for one batch (1..8); passed to worker.py as --threads.
    #[arg(long, default_value_t = 1, value_parser = clap::value_parser!(u8).range(1..=8))]
    worker_threads: u8,
    #[arg(long, default_value = "python")]
    python: String,
    /// Folder holding worker.py (the scribe package root).
    #[arg(long, default_value = ".")]
    worker_dir: String,
    #[arg(long, default_value = "info")]
    log_level: String,
    #[arg(long)]
    results: Option<String>,
    /// Emit `chapter_ready` events as source chapters complete and wait for `ok\n` on stdin after each.
    #[arg(long)]
    chapter_ready: bool,
}

#[derive(Deserialize)]
struct Manifest {
    v: u32,
    book_id: String,
    models_dir: String,
    device: String,
    cache_dir: String,
    workers: usize,
    batch_size: usize,
    chapters: Vec<ManifestChapter>,
}

#[derive(Deserialize)]
struct ManifestChapter {
    index: usize,
    title: String,
    sentences: Vec<ManifestSentence>,
}

#[derive(Deserialize)]
struct ManifestSentence {
    sid: usize,
    text: String,
    voice: String,
    speed: f32,
}

#[derive(Clone, Copy)]
enum Dispatch {
    Fixed,
    Shared,
}

impl Dispatch {
    fn from_env() -> Self {
        if std::env::var("SCRIBE_DISPATCH").as_deref() == Ok("shared") {
            Self::Shared
        } else {
            Self::Fixed
        }
    }

    fn name(self) -> &'static str {
        match self {
            Self::Fixed => "fixed",
            Self::Shared => "shared",
        }
    }
}

#[derive(Default)]
struct BatchCursor {
    chapter: usize,
    first_batch: usize,
}

impl BatchCursor {
    fn batch(
        &mut self,
        chapters: &[ManifestChapter],
        batch_size: usize,
        number: usize,
    ) -> Option<Batch> {
        while let Some(chapter) = chapters.get(self.chapter) {
            let batch_number = number - self.first_batch;
            let batch_count = chapter.sentences.len().div_ceil(batch_size);
            if batch_number < batch_count {
                let start = batch_number * batch_size;
                let items = chapter.sentences[start..]
                    .iter()
                    .take(batch_size)
                    .map(|s| BatchItem {
                        index: s.sid,
                        text: s.text.clone(),
                        voice: s.voice.clone(),
                        speed: s.speed,
                    })
                    .collect();
                return Some((
                    chapter.index,
                    format!("ch{}-b{batch_number}", chapter.index),
                    items,
                ));
            }
            self.first_batch += batch_count;
            self.chapter += 1;
        }
        None
    }
}

type WorkerResult = Result<Vec<(usize, Vec<ResultItem>)>, String>;
type WriteDeadline = Arc<Mutex<Option<Instant>>>;

struct WorkerInput {
    stdin: ChildStdin,
    deadline: WriteDeadline,
}

impl Write for WorkerInput {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.stdin.write(bytes)
    }

    fn write_all(&mut self, bytes: &[u8]) -> io::Result<()> {
        *self.deadline.lock().unwrap() = Some(Instant::now() + BATCH_TIMEOUT);
        let result = self.stdin.write_all(bytes);
        *self.deadline.lock().unwrap() = None;
        result
    }

    fn flush(&mut self) -> io::Result<()> {
        self.stdin.flush()
    }
}

struct WorkerProcess {
    index: usize,
    child: Child,
    thread: Option<JoinHandle<WorkerResult>>,
    write_deadline: WriteDeadline,
    shutdown_deadline: Option<Instant>,
}

impl WorkerProcess {
    fn poll(&mut self, by_chapter: &mut HashMap<usize, Vec<ResultItem>>) -> Result<bool, String> {
        if self.thread.as_ref().is_some_and(JoinHandle::is_finished) {
            let thread = self.thread.take().unwrap();
            let finished = thread
                .join()
                .map_err(|_| format!("worker {} thread panicked", self.index))??;
            for (chapter, items) in finished {
                by_chapter.entry(chapter).or_default().extend(items);
            }
            self.shutdown_deadline = Some(Instant::now() + SHUTDOWN_GRACE);
        }

        let now = Instant::now();
        if self
            .write_deadline
            .lock()
            .unwrap()
            .is_some_and(|deadline| now >= deadline)
        {
            return Err(format!(
                "worker {} write timed out after {BATCH_TIMEOUT:?}",
                self.index
            ));
        }
        let Some(deadline) = self.shutdown_deadline else {
            return Ok(false);
        };
        if self
            .child
            .try_wait()
            .map_err(|e| format!("worker {} wait failed: {e}", self.index))?
            .is_some()
        {
            return Ok(true);
        }
        if now >= deadline {
            tracing::warn!("worker {} did not exit after Shutdown", self.index);
            self.child
                .kill()
                .map_err(|e| format!("worker {} kill failed: {e}", self.index))?;
            return Ok(true);
        }
        Ok(false)
    }
}

#[derive(Serialize)]
struct ResultsFile {
    book_id: String,
    chapters: Vec<ChapterResult>,
}

#[derive(Serialize)]
struct ChapterResult {
    index: usize,
    title: String,
    results: Vec<ResultItem>,
}

fn emit_json(value: serde_json::Value) {
    println!("{value}");
    let _ = std::io::stdout().flush();
}

fn emit_progress(done: u64, total: u64, rtf: f64, eta_s: f64, cache_hit_rate: f64) {
    emit_json(serde_json::json!({
        "type": "progress",
        "done": done,
        "total": total,
        "rtf": rtf,
        "eta_s": eta_s,
        "cache_hit_rate": cache_hit_rate,
    }));
}

fn emit_state(state: &str) {
    emit_json(serde_json::json!({"type": "state", "state": state}));
}

fn emit_chapter_ready(chapter: usize, workers: &mut [WorkerProcess], stop: &AtomicBool) {
    emit_json(serde_json::json!({"type": "chapter_ready", "chapter": chapter}));
    if let Err(e) = wait_for_ack(&mut io::stdin().lock()) {
        kill_workers(workers, stop);
        fail("chapter_ready", &e);
    }
}

fn emit_error(kind: &str, message: &str) {
    emit_json(serde_json::json!({"type": "error", "kind": kind, "message": message}));
}

fn fail(kind: &str, message: &str) -> ! {
    emit_error(kind, message);
    std::process::exit(1);
}

fn effective_worker_count(
    arg_workers: usize,
    manifest_workers: usize,
    total_batches: usize,
    chapter_ready: bool,
) -> usize {
    let requested = arg_workers.min(manifest_workers).max(1);
    if chapter_ready {
        requested.min(total_batches)
    } else {
        requested
    }
}

struct ChapterReady {
    remaining: HashMap<usize, usize>,
    empty_chapters: Vec<usize>,
}

impl ChapterReady {
    fn new(chapters: &[ManifestChapter], batch_size: usize) -> Self {
        let mut remaining = HashMap::new();
        let mut empty_chapters = Vec::new();
        for chapter in chapters {
            let batches = chapter.sentences.len().div_ceil(batch_size);
            if batches == 0 {
                empty_chapters.push(chapter.index);
            } else {
                *remaining.entry(chapter.index).or_insert(0) += batches;
            }
        }
        Self {
            remaining,
            empty_chapters,
        }
    }

    fn record_batch(&mut self, chapter: usize) -> bool {
        let Some(left) = self.remaining.get_mut(&chapter) else {
            return false;
        };
        *left -= 1;
        if *left == 0 {
            self.remaining.remove(&chapter);
            true
        } else {
            false
        }
    }
}

fn wait_for_ack(reader: &mut impl BufRead) -> Result<(), String> {
    let mut line = String::new();
    let bytes = reader
        .read_line(&mut line)
        .map_err(|e| format!("failed to read chapter_ready acknowledgement: {e}"))?;
    if bytes == 0 {
        return Err("stdin closed while waiting for chapter_ready acknowledgement".to_string());
    }
    if line != "ok\n" {
        return Err(format!(
            "unexpected chapter_ready acknowledgement: {line:?}"
        ));
    }
    Ok(())
}

fn main() {
    let args = Args::parse();
    let filter = EnvFilter::from_str(&args.log_level).unwrap_or_else(|_| EnvFilter::new("info"));
    // stdout carries the JSON protocol; tracing must never write there.
    tracing_subscriber::fmt()
        .with_writer(std::io::stderr)
        .with_ansi(false)
        .with_env_filter(filter)
        .init();

    let manifest_str = match std::fs::read_to_string(&args.manifest) {
        Ok(s) => s,
        Err(e) => fail("manifest_read", &format!("failed to read manifest: {e}")),
    };
    let manifest: Arc<Manifest> = match serde_json::from_str(&manifest_str) {
        Ok(m) => Arc::new(m),
        Err(e) => fail("manifest_parse", &format!("failed to parse manifest: {e}")),
    };
    drop(manifest_str);
    if manifest.v != 1 {
        fail(
            "protocol_version",
            &format!("unsupported manifest version: {}", manifest.v),
        );
    }

    // Joins the Job Object before any worker is spawned; dropping it kills them.
    let _supervisor = match Supervisor::new() {
        Ok(s) => s,
        Err(e) => fail("supervisor", &format!("failed to create supervisor: {e}")),
    };

    let batch_size = args.batch_size.min(manifest.batch_size).max(1);
    let chapter_ready = args
        .chapter_ready
        .then(|| ChapterReady::new(&manifest.chapters, batch_size));
    let total_batches = chapter_ready
        .as_ref()
        .map_or(0, |c| c.remaining.values().sum());
    let worker_count = effective_worker_count(
        args.workers,
        manifest.workers,
        total_batches,
        args.chapter_ready,
    );

    let dispatch = Dispatch::from_env();
    tracing::info!("dispatch={}", dispatch.name());
    let mut children = spawn_workers(&args, &manifest, worker_count);
    let io = match handshake(&mut children) {
        Ok(io) => io,
        Err(e) => {
            for child in &mut children {
                let _ = child.kill();
            }
            fail("handshake", &e);
        }
    };
    let total_sentences: u64 = manifest
        .chapters
        .iter()
        .map(|c| c.sentences.len() as u64)
        .sum();

    emit_state("running");
    let (tx, rx) = mpsc::sync_channel(0);
    let stop = Arc::new(AtomicBool::new(false));
    let shared_next = Arc::new(AtomicUsize::new(0));
    let mut workers = Vec::new();
    for (link, child) in io.into_iter().zip(children) {
        let WorkerLink {
            index,
            stdin,
            frames,
            timeout,
        } = link;
        let tx = tx.clone();
        let stop = Arc::clone(&stop);
        let manifest = Arc::clone(&manifest);
        let shared_next = Arc::clone(&shared_next);
        let write_deadline = WriteDeadline::default();
        let input = WorkerInput {
            stdin,
            deadline: Arc::clone(&write_deadline),
        };
        let thread = thread::spawn(move || {
            let mut fixed = (index..).step_by(worker_count);
            let mut cursor = BatchCursor::default();
            let work = std::iter::from_fn(|| {
                let number = match dispatch {
                    Dispatch::Fixed => fixed.next().unwrap(),
                    Dispatch::Shared => shared_next.fetch_add(1, Ordering::Relaxed),
                };
                cursor.batch(&manifest.chapters, batch_size, number)
            });
            let link = WorkerLink {
                index,
                stdin: input,
                frames,
                timeout,
            };
            run_worker(link, work, &stop, &tx)
        });
        workers.push(WorkerProcess {
            index,
            child,
            thread: Some(thread),
            write_deadline,
            shutdown_deadline: None,
        });
    }
    drop(tx);

    let mut by_chapter = collect_workers(workers, rx, total_sentences, &stop, chapter_ready);

    let results = ResultsFile {
        book_id: manifest.book_id.clone(),
        chapters: manifest
            .chapters
            .iter()
            .map(|chapter| {
                let mut items = by_chapter.remove(&chapter.index).unwrap_or_default();
                items.sort_by_key(|r| r.index);
                ChapterResult {
                    index: chapter.index,
                    title: chapter.title.clone(),
                    results: items,
                }
            })
            .collect(),
    };
    let results_path = match &args.results {
        Some(path) => PathBuf::from(path),
        None => default_results_path(&args.manifest),
    };
    if let Err(e) = write_results(&results_path, &results) {
        fail(
            "results",
            &format!("failed to write results to {}: {e}", results_path.display()),
        );
    }
    tracing::info!("results written to {}", results_path.display());
    emit_state("done");
    // Dropping the last job handle would kill this process (a job member) during teardown; let process exit close it.
    std::mem::forget(_supervisor);
}

fn kill_workers(workers: &mut [WorkerProcess], stop: &AtomicBool) {
    stop.store(true, Ordering::SeqCst);
    for worker in workers {
        let _ = worker.child.kill();
    }
}

fn collect_workers(
    mut workers: Vec<WorkerProcess>,
    progress: Receiver<Progress>,
    total_sentences: u64,
    stop: &AtomicBool,
    mut chapter_ready: Option<ChapterReady>,
) -> HashMap<usize, Vec<ResultItem>> {
    if let Some(tracker) = chapter_ready.as_mut() {
        for chapter in tracker.empty_chapters.drain(..) {
            emit_chapter_ready(chapter, &mut workers, stop);
        }
    }

    let start = Instant::now();
    let (mut done, mut audio_ms, mut hits) = (0u64, 0u64, 0u64);
    let mut by_chapter = HashMap::new();
    loop {
        match progress.recv_timeout(SUPERVISOR_POLL) {
            Ok(update) => {
                done += update.sentences;
                audio_ms += update.audio_ms;
                hits += update.cache_hits;
                let elapsed = start.elapsed().as_secs_f64();
                let rtf = if elapsed > 0.0 {
                    audio_ms as f64 / 1000.0 / elapsed
                } else {
                    0.0
                };
                let per_s = if elapsed > 0.0 {
                    done as f64 / elapsed
                } else {
                    0.0
                };
                let eta = if per_s > 0.0 {
                    total_sentences.saturating_sub(done) as f64 / per_s
                } else {
                    0.0
                };
                let hit_rate = if done > 0 {
                    hits as f64 / done as f64
                } else {
                    0.0
                };
                emit_progress(done, total_sentences, rtf, eta, hit_rate);
                if let Some(tracker) = chapter_ready.as_mut() {
                    if tracker.record_batch(update.chapter) {
                        emit_chapter_ready(update.chapter, &mut workers, stop);
                    }
                }
            }
            Err(RecvTimeoutError::Timeout) => {}
            Err(RecvTimeoutError::Disconnected) if workers.is_empty() => return by_chapter,
            Err(RecvTimeoutError::Disconnected) => thread::sleep(SUPERVISOR_POLL),
        }
        let mut index = 0;
        while index < workers.len() {
            match workers[index].poll(&mut by_chapter) {
                Ok(true) => {
                    workers.swap_remove(index);
                }
                Ok(false) => index += 1,
                Err(e) => {
                    kill_workers(&mut workers, stop);
                    fail("worker", &e);
                }
            }
        }
    }
}

/// `results.json` next to the manifest, so a run without `--results` leaves its output beside its input.
fn default_results_path(manifest: &str) -> PathBuf {
    Path::new(manifest).with_file_name("results.json")
}

fn write_results(path: &Path, results: &ResultsFile) -> std::io::Result<()> {
    let json = serde_json::to_string_pretty(results).map_err(std::io::Error::other)?;
    std::fs::write(path, json)
}

/// Arguments for one worker, after the Python executable.
fn worker_argv(script: &Path, manifest: &Manifest, worker_threads: u8) -> Vec<String> {
    let mut argv = vec![
        script.display().to_string(),
        "--models-dir".into(),
        manifest.models_dir.clone(),
        "--device".into(),
        manifest.device.clone(),
        "--cache-dir".into(),
        manifest.cache_dir.clone(),
    ];
    // Sent only above 1: worker.py defaults to 1, and a default run keeps the pre-RP2 argv.
    if worker_threads > 1 {
        argv.push("--threads".into());
        argv.push(worker_threads.to_string());
    }
    argv
}

fn spawn_workers(args: &Args, manifest: &Manifest, worker_count: usize) -> Vec<Child> {
    let worker_dir = Path::new(&args.worker_dir);
    let script = worker_dir.join("worker.py");
    if !script.is_file() {
        fail(
            "worker_dir",
            &format!("worker.py not found in {}", worker_dir.display()),
        );
    }

    let mut children = Vec::new();
    for i in 0..worker_count {
        let mut cmd = Command::new(&args.python);
        cmd.args(worker_argv(&script, manifest, args.worker_threads))
            .current_dir(worker_dir)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            // Inherited, never piped: nobody reads it, and a full pipe would
            // block the worker (and the whole build) forever.
            .stderr(Stdio::inherit());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x08000000); // CREATE_NO_WINDOW
        }
        match cmd.spawn() {
            Ok(child) => {
                children.push(child);
                tracing::info!("spawned worker {i}");
            }
            Err(e) => {
                for child in &mut children {
                    let _ = child.kill();
                }
                fail("spawn", &format!("failed to spawn worker {i}: {e}"));
            }
        }
    }
    children
}

fn handshake(children: &mut [Child]) -> Result<Vec<WorkerLink<ChildStdin>>, String> {
    let worker_count = children.len();
    let mut io = Vec::new();
    for (i, child) in children.iter_mut().enumerate() {
        let mut stdin = child
            .stdin
            .take()
            .ok_or_else(|| format!("worker {i} has no stdin"))?;
        let stdout = child
            .stdout
            .take()
            .ok_or_else(|| format!("worker {i} has no stdout"))?;
        let hello = Envelope {
            v: PROTOCOL_VERSION,
            id: format!("hello-{i}"),
            body: MessageBody::Hello {
                protocol_version: PROTOCOL_VERSION,
            },
        };
        stdin
            .write_all(&encode_frame(&hello))
            .map_err(|e| format!("worker {i} write failed: {e}"))?;
        let frames = spawn_frame_reader(BufReader::new(stdout));
        match next_frame(i, &frames, STARTUP_TIMEOUT)? {
            Envelope {
                id,
                body: MessageBody::Ready { providers, .. },
                ..
            } if id == hello.id => {
                tracing::info!(
                    "worker {} ready ({} workers): {:?}",
                    i,
                    worker_count,
                    providers
                );
            }
            Envelope {
                id,
                body: MessageBody::Ready { .. },
                ..
            } => {
                return Err(format!(
                    "worker {i} sent Ready with id {id:?}, expected {:?}",
                    hello.id
                ));
            }
            _ => return Err(format!("worker {i} sent an unexpected reply")),
        }
        io.push(WorkerLink {
            index: i,
            stdin,
            frames,
            timeout: BATCH_TIMEOUT,
        });
    }
    Ok(io)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn batch_cursor_skips_empty_chapters_and_keeps_sentence_boundaries() {
        let chapter = |index, ids: &[usize]| ManifestChapter {
            index,
            title: String::new(),
            sentences: ids
                .iter()
                .map(|&sid| ManifestSentence {
                    sid,
                    text: format!("Sentence {sid}."),
                    voice: "am_adam".into(),
                    speed: 1.0,
                })
                .collect(),
        };
        let chapters = [
            chapter(4, &[7, 9, 10]),
            chapter(5, &[]),
            chapter(8, &[2, 3, 5]),
        ];
        let mut cursor = BatchCursor::default();
        let batches: Vec<_> = [1, 3, 5]
            .into_iter()
            .map_while(|number| cursor.batch(&chapters, 2, number))
            .map(|(chapter, id, items)| {
                (
                    chapter,
                    id,
                    items.into_iter().map(|item| item.index).collect::<Vec<_>>(),
                )
            })
            .collect();
        assert_eq!(
            batches,
            [
                (4, String::from("ch4-b1"), vec![10]),
                (8, String::from("ch8-b1"), vec![5])
            ]
        );
    }

    #[test]
    fn default_results_path_sits_next_to_the_manifest() {
        let nested = default_results_path("work/build_manifest.json");
        assert_eq!(nested, Path::new("work").join("results.json"));
        assert_eq!(
            default_results_path("build_manifest.json"),
            Path::new("results.json")
        );
    }

    fn parse(extra: &[&str]) -> Result<Args, clap::Error> {
        let base = ["scribe-orchestrator", "--manifest", "m.json"];
        Args::try_parse_from(base.into_iter().chain(extra.iter().copied()))
    }

    #[test]
    fn worker_threads_accepts_1_to_8_and_defaults_to_1() {
        assert_eq!(parse(&[]).unwrap().worker_threads, 1);
        assert_eq!(parse(&["--worker-threads", "8"]).unwrap().worker_threads, 8);
        assert!(parse(&["--worker-threads", "0"]).is_err());
        assert!(parse(&["--worker-threads", "9"]).is_err());
    }

    #[test]
    fn worker_argv_passes_the_thread_count() {
        let manifest: Manifest = serde_json::from_str(
            r#"{"v":1,"book_id":"b","models_dir":"models","device":"cpu","cache_dir":"cache","workers":2,"batch_size":32,"chapters":[]}"#,
        )
        .unwrap();
        let argv = worker_argv(Path::new("worker.py"), &manifest, 4);
        assert!(argv.windows(2).any(|w| w == ["--threads", "4"]), "{argv:?}");
        let default = worker_argv(Path::new("worker.py"), &manifest, 1);
        assert!(!default.iter().any(|a| a == "--threads"), "{default:?}");
    }

    #[test]
    fn chapter_ready_flag_defaults_off_and_can_be_enabled() {
        assert!(!parse(&[]).unwrap().chapter_ready);
        assert!(parse(&["--chapter-ready"]).unwrap().chapter_ready);
    }

    #[test]
    fn worker_count_is_capped_to_available_frames_only_in_chapter_ready_mode() {
        assert_eq!(effective_worker_count(2, 2, 0, false), 2);
        assert_eq!(effective_worker_count(2, 2, 1, false), 2);
        assert_eq!(effective_worker_count(2, 2, 0, true), 0);
        assert_eq!(effective_worker_count(2, 2, 1, true), 1);
        assert_eq!(effective_worker_count(4, 3, 5, true), 3);
        assert_eq!(effective_worker_count(1, 3, 5, true), 1);
    }

    #[test]
    fn wait_for_ack_requires_exact_ok_newline() {
        let mut ok = io::Cursor::new(b"ok\nok\n");
        assert!(wait_for_ack(&mut ok).is_ok());
        assert!(wait_for_ack(&mut ok).is_ok());
        assert!(wait_for_ack(&mut ok).is_err());

        for bad in [&b"ok\r\n"[..], b"ok", b"no\n", b"\n", b""] {
            let mut cursor = io::Cursor::new(bad);
            assert!(wait_for_ack(&mut cursor).is_err(), "accepted {bad:?}");
        }
    }

    #[test]
    fn results_write_failure_is_reported() {
        let missing = std::env::temp_dir()
            .join(format!("no-such-dir-{}", std::process::id()))
            .join("results.json");
        let results = ResultsFile {
            book_id: "b".to_string(),
            chapters: Vec::new(),
        };
        assert!(write_results(&missing, &results).is_err());
    }
}
