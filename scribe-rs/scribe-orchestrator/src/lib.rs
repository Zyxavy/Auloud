pub mod protocol;
pub mod supervisor;

pub use protocol::*;

use std::collections::BTreeMap;
use std::io::{self, Read, Write};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError, SyncSender};
use std::time::Duration;

/// Longest wait for a worker's Ready reply (loading a model on CPU can be slow).
pub const STARTUP_TIMEOUT: Duration = Duration::from_secs(300);
/// Longest wait for one batch reply; a slow CPU worker on a long batch must not be killed early.
pub const BATCH_TIMEOUT: Duration = Duration::from_secs(600);
/// Largest frame accepted from a worker. Checked before the payload is allocated.
pub const MAX_FRAME_BYTES: usize = 16 * 1024 * 1024;

/// One batch of work: chapter index, batch id, items.
pub type Batch = (usize, String, Vec<BatchItem>);

/// Per-batch totals reported after a validated batch finishes.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Progress {
    pub chapter: usize,
    pub sentences: u64,
    pub audio_ms: u64,
    pub cache_hits: u64,
}
/// What a worker's reader thread hands over: one frame, or why the stream ended.
pub type Frame = Result<Envelope, FrameError>;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum FrameError {
    /// The worker closed its stdout (it exited, or died mid-frame).
    Closed,
    /// The stream failed to read.
    Io(String),
    /// A bad length prefix or an undecodable payload.
    Invalid(String),
}

/// Everything a worker thread needs: its index, its stdin, its reader channel and the reply timeout.
pub struct WorkerLink<W> {
    pub index: usize,
    pub stdin: W,
    pub frames: Receiver<Frame>,
    pub timeout: Duration,
}

pub fn encode_frame(env: &Envelope) -> Vec<u8> {
    let json = serde_json::to_vec(env).unwrap();
    let mut frame = Vec::with_capacity(4 + json.len());
    frame.extend_from_slice(&(json.len() as u32).to_le_bytes());
    frame.extend_from_slice(&json);
    frame
}

pub fn read_frame_sync<R: Read>(reader: &mut R) -> Result<Envelope, FrameError> {
    let mut hdr = [0u8; 4];
    reader.read_exact(&mut hdr).map_err(frame_io_error)?;
    let n = u32::from_le_bytes(hdr) as usize;
    if n == 0 || n > MAX_FRAME_BYTES {
        return Err(FrameError::Invalid(format!("bad frame size {n}")));
    }
    let mut buf = vec![0u8; n];
    reader.read_exact(&mut buf).map_err(frame_io_error)?;
    serde_json::from_slice(&buf).map_err(|e| FrameError::Invalid(e.to_string()))
}

fn frame_io_error(err: io::Error) -> FrameError {
    if err.kind() == io::ErrorKind::UnexpectedEof {
        FrameError::Closed
    } else {
        FrameError::Io(err.to_string())
    }
}

/// Reads frames on a background thread so the caller can wait with a timeout.
/// The channel queues at most one reply. The thread sends the first error and exits.
pub fn spawn_frame_reader<R: Read + Send + 'static>(mut reader: R) -> Receiver<Frame> {
    let (tx, rx) = mpsc::sync_channel(1);
    std::thread::spawn(move || loop {
        let frame = read_frame_sync(&mut reader);
        let failed = frame.is_err();
        if tx.send(frame).is_err() || failed {
            break;
        }
    });
    rx
}

/// Waits for worker `index`'s next reply. An error names the worker; the caller kills the child.
pub fn next_frame(
    index: usize,
    frames: &Receiver<Frame>,
    timeout: Duration,
) -> Result<Envelope, String> {
    match frames.recv_timeout(timeout) {
        Ok(Ok(env)) if env.v != PROTOCOL_VERSION => Err(format!(
            "worker {index} sent protocol version {}, expected {PROTOCOL_VERSION}",
            env.v
        )),
        Ok(Ok(env)) => Ok(env),
        Ok(Err(FrameError::Closed)) | Err(RecvTimeoutError::Disconnected) => {
            Err(format!("worker {index} exited"))
        }
        Ok(Err(FrameError::Io(e))) => Err(format!("worker {index} read failed: {e}")),
        Ok(Err(FrameError::Invalid(e))) => Err(format!("worker {index} sent a bad frame: {e}")),
        Err(RecvTimeoutError::Timeout) => {
            Err(format!("worker {index} timed out after {timeout:?}"))
        }
    }
}

/// Pulls batches as the worker becomes available, returning `(chapter, results)` per batch.
/// A failure sets `stop` so the other workers stop before their next batch.
pub fn run_worker<W: Write>(
    mut link: WorkerLink<W>,
    work: impl IntoIterator<Item = Batch>,
    stop: &AtomicBool,
    progress: &SyncSender<Progress>,
) -> Result<Vec<(usize, Vec<ResultItem>)>, String> {
    let mut finished = Vec::new();
    let mut work = work.into_iter();
    while !stop.load(Ordering::SeqCst) {
        let Some((chapter, batch_id, items)) = work.next() else {
            break;
        };
        if stop.load(Ordering::SeqCst) {
            break;
        }
        match synth_batch(&mut link, batch_id, items) {
            Ok(results) => {
                let audio_ms = results.iter().map(|r| r.duration_ms).sum();
                let cache_hits = results.iter().filter(|r| r.cache_hit).count() as u64;
                let update = Progress {
                    chapter,
                    sentences: results.len() as u64,
                    audio_ms,
                    cache_hits,
                };
                finished.push((chapter, results));
                if progress.send(update).is_err() {
                    stop.store(true, Ordering::SeqCst);
                    break;
                }
            }
            Err(e) => {
                stop.store(true, Ordering::SeqCst);
                return Err(e);
            }
        }
    }
    let shutdown = Envelope {
        v: PROTOCOL_VERSION,
        id: "shutdown".to_string(),
        body: MessageBody::Shutdown,
    };
    let _ = link.stdin.write_all(&encode_frame(&shutdown));
    let _ = link.stdin.flush();
    Ok(finished)
}

fn synth_batch<W: Write>(
    link: &mut WorkerLink<W>,
    batch_id: String,
    items: Vec<BatchItem>,
) -> Result<Vec<ResultItem>, String> {
    let index = link.index;
    let mut expected: BTreeMap<_, _> = items.iter().map(|item| (item.index, false)).collect();
    if expected.len() != items.len() {
        return Err(format!(
            "batch {batch_id} contains duplicate sentence indexes"
        ));
    }
    let batch = Envelope {
        v: PROTOCOL_VERSION,
        id: batch_id.clone(),
        body: MessageBody::SynthBatch { batch_id, items },
    };
    link.stdin
        .write_all(&encode_frame(&batch))
        .and_then(|_| link.stdin.flush())
        .map_err(|e| format!("worker {index} write failed: {e}"))?;
    let reply = next_frame(index, &link.frames, link.timeout)?;
    if reply.id != batch.id {
        return Err(format!(
            "worker {index} replied with id {}, expected {}",
            reply.id, batch.id
        ));
    }
    let (reply_batch_id, results) = match reply.body {
        MessageBody::BatchDone { batch_id, results } => (batch_id, Ok(results)),
        MessageBody::BatchError {
            batch_id, message, ..
        } => (batch_id, Err(message)),
        _ => return Err(format!("worker {index} sent an unexpected reply")),
    };
    if reply_batch_id != batch.id {
        return Err(format!(
            "worker {index} replied with batch id {reply_batch_id}, expected {}",
            batch.id
        ));
    }

    let results = results?;
    for result in &results {
        let sid = result.index;
        match expected.get_mut(&sid) {
            Some(seen @ false) => *seen = true,
            Some(true) => {
                return Err(format!(
                    "worker {index} returned duplicate sentence {sid} for batch {}",
                    batch.id
                ));
            }
            None => {
                return Err(format!(
                    "worker {index} returned unexpected sentence {sid} for batch {}",
                    batch.id
                ));
            }
        }
    }
    if let Some((sid, _)) = expected.into_iter().find(|(_, seen)| !*seen) {
        return Err(format!(
            "worker {index} omitted sentence {sid} for batch {}",
            batch.id
        ));
    }
    Ok(results)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Cursor, Read};
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::mpsc;
    use std::time::Duration;

    /// A reader that blocks until the test drops its sender, then reports EOF.
    struct Silent(mpsc::Receiver<()>);

    impl Read for Silent {
        fn read(&mut self, _buf: &mut [u8]) -> std::io::Result<usize> {
            let _ = self.0.recv();
            Ok(0)
        }
    }

    fn batch_error(id: &str, message: &str) -> Frame {
        Ok(Envelope {
            v: PROTOCOL_VERSION,
            id: id.to_string(),
            body: MessageBody::BatchError {
                batch_id: id.to_string(),
                kind: "synth".to_string(),
                message: message.to_string(),
                retryable: false,
            },
        })
    }

    fn one_batch() -> Vec<Batch> {
        vec![(1, "ch1-b0".to_string(), Vec::new())]
    }

    fn batch_with_sentences() -> Batch {
        let items = [1, 2]
            .into_iter()
            .map(|index| BatchItem {
                index,
                text: format!("Sentence {index}."),
                voice: "am_adam".to_string(),
                speed: 1.0,
            })
            .collect();
        (1, "ch1-b0".to_string(), items)
    }

    fn batch_done(indexes: &[usize]) -> Envelope {
        let results = indexes
            .iter()
            .map(|&index| ResultItem {
                index,
                cache_key: format!("k{index}"),
                cache_hit: true,
                audio_path: format!("p{index}.flac"),
                duration_ms: 500,
                sample_rate: 24000,
            })
            .collect();
        Envelope {
            v: PROTOCOL_VERSION,
            id: "ch1-b0".to_string(),
            body: MessageBody::BatchDone {
                batch_id: "ch1-b0".to_string(),
                results,
            },
        }
    }

    #[test]
    fn zero_length_prefix_is_an_error() {
        let mut reader = Cursor::new(vec![0u8, 0, 0, 0]);
        assert!(matches!(
            read_frame_sync(&mut reader),
            Err(FrameError::Invalid(_))
        ));
    }

    #[test]
    fn oversize_prefix_is_rejected_before_the_payload_is_read() {
        // Only the header follows. A size check that ran after reading the payload would say Closed.
        let mut reader = Cursor::new(vec![0xFFu8; 4]);
        match read_frame_sync(&mut reader) {
            Err(FrameError::Invalid(message)) => {
                assert!(message.contains("4294967295"), "{message}")
            }
            other => panic!("expected Invalid, got {other:?}"),
        }
    }

    #[test]
    fn truncated_payload_is_an_error() {
        let mut bytes = 10u32.to_le_bytes().to_vec();
        bytes.extend_from_slice(b"{\"v\"");
        let mut reader = Cursor::new(bytes);
        assert_eq!(
            read_frame_sync(&mut reader).unwrap_err(),
            FrameError::Closed
        );
    }

    #[test]
    fn encoded_frame_round_trips() {
        let env = Envelope {
            v: PROTOCOL_VERSION,
            id: "x".to_string(),
            body: MessageBody::Shutdown,
        };
        let mut reader = Cursor::new(encode_frame(&env));
        assert_eq!(read_frame_sync(&mut reader).unwrap().id, "x");
    }

    #[test]
    fn silent_worker_times_out_with_a_message_naming_it() {
        let (_keep_alive, silent) = mpsc::channel::<()>();
        let frames = spawn_frame_reader(Silent(silent));
        let err = next_frame(3, &frames, Duration::from_millis(50)).unwrap_err();
        assert_eq!(err, "worker 3 timed out after 50ms");
    }

    #[test]
    fn worker_protocol_version_must_match() {
        let mut reply = batch_done(&[]);
        reply.v = PROTOCOL_VERSION + 1;
        let reader = Cursor::new(encode_frame(&reply));
        let frames = spawn_frame_reader(reader);
        let error = next_frame(3, &frames, Duration::from_secs(5)).unwrap_err();
        assert_eq!(error, "worker 3 sent protocol version 2, expected 1");
    }

    #[test]
    fn silent_batch_times_out_and_sets_stop() {
        let (_keep_alive, silent) = mpsc::channel::<()>();
        let link = WorkerLink {
            index: 2,
            stdin: Vec::new(),
            frames: spawn_frame_reader(Silent(silent)),
            timeout: Duration::from_millis(50),
        };
        let stop = AtomicBool::new(false);
        let (progress, progress_rx) = mpsc::sync_channel(1);
        let work = std::iter::once(batch_with_sentences()).chain(std::iter::once_with(|| {
            panic!("worker pulled work after timing out")
        }));
        let err = run_worker(link, work, &stop, &progress).unwrap_err();
        assert_eq!(err, "worker 2 timed out after 50ms");
        assert!(stop.load(Ordering::SeqCst));
        assert!(matches!(
            progress_rx.try_recv(),
            Err(mpsc::TryRecvError::Empty)
        ));
    }

    #[test]
    fn worker_error_sets_stop_for_the_others() {
        let (tx, rx) = mpsc::channel();
        tx.send(batch_error("ch1-b0", "boom")).unwrap();
        let link = WorkerLink {
            index: 0,
            stdin: Vec::new(),
            frames: rx,
            timeout: Duration::from_secs(5),
        };
        let stop = AtomicBool::new(false);
        let (progress, _progress_rx) = mpsc::sync_channel(1);
        assert_eq!(
            run_worker(link, one_batch(), &stop, &progress).unwrap_err(),
            "boom"
        );
        assert!(stop.load(Ordering::SeqCst));
    }

    #[test]
    fn stopped_worker_sends_no_batch_only_shutdown() {
        let (_tx, rx) = mpsc::channel::<Frame>();
        let mut sent = Vec::new();
        let link = WorkerLink {
            index: 1,
            stdin: &mut sent,
            frames: rx,
            timeout: Duration::from_secs(5),
        };
        let stop = AtomicBool::new(true);
        let (progress, _progress_rx) = mpsc::sync_channel(1);
        let work = std::iter::once_with(|| panic!("stopped worker pulled work"));
        assert!(run_worker(link, work, &stop, &progress).unwrap().is_empty());
        let mut sink = Cursor::new(sent);
        let shutdown = read_frame_sync(&mut sink).unwrap();
        assert!(matches!(shutdown.body, MessageBody::Shutdown));
        assert_eq!(read_frame_sync(&mut sink).unwrap_err(), FrameError::Closed);
    }

    #[test]
    fn cancellation_while_pulling_a_batch_sends_only_shutdown() {
        let (_tx, rx) = mpsc::channel();
        let mut sent = Vec::new();
        let link = WorkerLink {
            index: 1,
            stdin: &mut sent,
            frames: rx,
            timeout: Duration::from_secs(5),
        };
        let stop = AtomicBool::new(false);
        let (progress, _progress_rx) = mpsc::sync_channel(1);
        let work = std::iter::once_with(|| {
            stop.store(true, Ordering::SeqCst);
            batch_with_sentences()
        });
        assert!(run_worker(link, work, &stop, &progress).unwrap().is_empty());
        let mut sink = Cursor::new(sent);
        assert!(matches!(
            read_frame_sync(&mut sink).unwrap().body,
            MessageBody::Shutdown
        ));
        assert_eq!(read_frame_sync(&mut sink).unwrap_err(), FrameError::Closed);
    }

    #[test]
    fn healthy_batch_reports_progress_and_results() {
        let (tx, rx) = mpsc::channel();
        tx.send(Ok(batch_done(&[2, 1]))).unwrap();
        let mut sent = Vec::new();
        let link = WorkerLink {
            index: 0,
            stdin: &mut sent,
            frames: rx,
            timeout: Duration::from_secs(5),
        };
        let stop = AtomicBool::new(false);
        let (progress, progress_rx) = mpsc::sync_channel(1);
        let finished = run_worker(link, [batch_with_sentences()], &stop, &progress).unwrap();
        let [(chapter, results)] = finished.as_slice() else {
            panic!("expected one finished batch");
        };
        assert_eq!(*chapter, 1);
        assert_eq!(
            results
                .iter()
                .map(|result| result.index)
                .collect::<Vec<_>>(),
            [2, 1]
        );
        assert_eq!(
            progress_rx.try_recv().unwrap(),
            Progress {
                chapter: 1,
                sentences: 2,
                audio_ms: 1000,
                cache_hits: 2,
            }
        );
        assert!(!stop.load(Ordering::SeqCst));
    }

    #[test]
    fn malformed_batch_replies_stop_the_run_without_reporting_progress() {
        let mut wrong_id = batch_done(&[1, 2]);
        wrong_id.id = "stale".into();
        let wrong_batch = batch_error("stale", "boom").map(|mut reply| {
            reply.id = "ch1-b0".into();
            reply
        });
        for (reply, expected) in [
            (Ok(wrong_id), "replied with id stale"),
            (wrong_batch, "replied with batch id stale"),
            (Ok(batch_done(&[1])), "omitted sentence 2"),
            (Ok(batch_done(&[1, 1])), "returned duplicate sentence 1"),
            (Ok(batch_done(&[1, 3])), "returned unexpected sentence 3"),
        ] {
            let (tx, rx) = mpsc::channel();
            tx.send(reply).unwrap();
            let link = WorkerLink {
                index: 0,
                stdin: Vec::new(),
                frames: rx,
                timeout: Duration::from_secs(5),
            };
            let stop = AtomicBool::new(false);
            let (progress, progress_rx) = mpsc::sync_channel(1);
            let error = run_worker(link, [batch_with_sentences()], &stop, &progress).unwrap_err();
            assert!(error.contains(expected), "{error}");
            assert!(stop.load(Ordering::SeqCst));
            assert!(matches!(
                progress_rx.try_recv(),
                Err(mpsc::TryRecvError::Empty)
            ));
        }
    }
}
