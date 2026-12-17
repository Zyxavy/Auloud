//! End-to-end process tests for `--chapter-ready` mode with the real orchestrator and fake worker.
use serde_json::{json, Value};
use std::fs;
use std::io::{BufRead, BufReader, Write};
use std::path::PathBuf;
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::mpsc::{self, Receiver};
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

struct TestDir(PathBuf);

impl TestDir {
    fn new(tag: &str, workers: usize, batch_size: usize, chapters: Value) -> Self {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!(
            "scribe-chready-{tag}-{}-{nonce}",
            std::process::id()
        ));
        fs::create_dir(&dir).unwrap();
        let manifest = json!({
            "v": 1,
            "book_id": "chapter-ready-test",
            "models_dir": "models",
            "device": "cpu",
            "cache_dir": "cache",
            "workers": workers,
            "batch_size": batch_size,
            "chapters": chapters,
        });
        fs::write(dir.join("worker.py"), "").unwrap();
        fs::write(dir.join("manifest.json"), manifest.to_string()).unwrap();
        Self(dir)
    }

    fn spawn(&self, mode: &str, shared: bool) -> LiveOrchestrator {
        let mut command = Command::new(env!("CARGO_BIN_EXE_scribe-orchestrator"));
        command
            .arg("--manifest")
            .arg(self.0.join("manifest.json"))
            .args(["--workers", "4", "--chapter-ready"])
            .arg("--python")
            .arg(env!("CARGO_BIN_EXE_fake-worker"))
            .arg("--worker-dir")
            .arg(&self.0)
            .args(["--log-level", "warn"])
            .env("FAKE_WORKER_MODE", mode)
            .env_remove("SCRIBE_DISPATCH")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::inherit());
        if shared {
            command.env("SCRIBE_DISPATCH", "shared");
        }
        let mut child = command.spawn().expect("spawn orchestrator");
        let stdin = child.stdin.take().expect("orchestrator stdin");
        let stdout = child.stdout.take().expect("orchestrator stdout");
        let (tx, rx) = mpsc::channel();
        thread::spawn(move || {
            for line in BufReader::new(stdout).lines() {
                let Ok(line) = line else { break };
                if line.trim().is_empty() {
                    continue;
                }
                let value: Value = serde_json::from_str(&line)
                    .unwrap_or_else(|e| panic!("invalid stdout JSON {line:?}: {e}"));
                if tx.send(value).is_err() {
                    break;
                }
            }
        });
        LiveOrchestrator {
            child,
            stdin: Some(stdin),
            events: rx,
        }
    }
}

impl Drop for TestDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

struct LiveOrchestrator {
    child: Child,
    stdin: Option<ChildStdin>,
    events: Receiver<Value>,
}

impl LiveOrchestrator {
    fn next_event(&self) -> Value {
        self.events
            .recv_timeout(Duration::from_secs(8))
            .expect("timed out waiting for orchestrator event")
    }

    fn ack(&mut self) {
        self.send_raw(b"ok\n");
    }

    fn send_raw(&mut self, bytes: &[u8]) {
        let stdin = self.stdin.as_mut().expect("stdin already closed");
        stdin.write_all(bytes).expect("write raw stdin");
        stdin.flush().expect("flush raw stdin");
    }

    fn close_stdin(&mut self) {
        self.stdin.take();
    }

    fn wait_exit(mut self) -> std::process::ExitStatus {
        self.child.wait().expect("wait orchestrator")
    }
}

impl Drop for LiveOrchestrator {
    fn drop(&mut self) {
        if self.child.try_wait().ok().flatten().is_none() {
            let _ = self.child.kill();
            let _ = self.child.wait();
        }
    }
}

fn sentences(texts: &[&str]) -> Value {
    json!(texts
        .iter()
        .enumerate()
        .map(|(sid, text)| json!({"sid": sid, "text": text, "voice": "fake", "speed": 1.0}))
        .collect::<Vec<_>>())
}

#[test]
fn multi_batch_and_zero_sentence_chapters_emit_once_after_all_batches() {
    let dir = TestDir::new(
        "multi-batch",
        2,
        2,
        json!([
            {"index": 201, "title": "Ch 201", "sentences": sentences(&["a", "b", "c"])},
            {"index": 202, "title": "Empty", "sentences": []},
            {"index": 203, "title": "Ch 203", "sentences": sentences(&["d"])},
        ]),
    );
    let mut orch = dir.spawn("chapter_ready", false);

    let mut ready = Vec::new();
    let mut done_when_201_ready = None;
    let mut last_done = 0u64;
    let mut saw_running = false;

    loop {
        let event = orch.next_event();
        match event["type"].as_str() {
            Some("state") => match event["state"].as_str() {
                Some("running") => saw_running = true,
                Some("done") => {
                    break;
                }
                other => panic!("unexpected state {other:?}"),
            },
            Some("progress") => {
                last_done = event["done"].as_u64().unwrap();
                assert_eq!(event["total"].as_u64().unwrap(), 4);
            }
            Some("chapter_ready") => {
                let chapter = event["chapter"].as_u64().unwrap();
                if chapter == 201 {
                    done_when_201_ready = Some(last_done);
                }
                ready.push(chapter);
                orch.ack();
            }
            other => panic!("unexpected event {other:?}: {event}"),
        }
    }

    assert!(orch.wait_exit().success());
    assert!(saw_running);
    assert_eq!(ready[0], 202);
    let mut sorted = ready.clone();
    sorted.sort_unstable();
    assert_eq!(sorted, [201, 202, 203]);
    assert!(
        done_when_201_ready.unwrap() >= 3,
        "201 signaled too early at done={done_when_201_ready:?}"
    );

    let results: Value =
        serde_json::from_slice(&fs::read(dir.0.join("results.json")).unwrap()).unwrap();
    let chapters = results["chapters"].as_array().unwrap();
    assert_eq!(
        chapters
            .iter()
            .map(|c| c["index"].as_u64().unwrap())
            .collect::<Vec<_>>(),
        [201, 202, 203]
    );
    assert_eq!(chapters[0]["results"].as_array().unwrap().len(), 3);
    assert_eq!(chapters[1]["results"].as_array().unwrap().len(), 0);
    assert_eq!(chapters[2]["results"].as_array().unwrap().len(), 1);
}

#[test]
fn out_of_order_chapter_ready_arrives_before_slow_chapter_finishes() {
    for shared in [false, true] {
        let tag = if shared {
            "out-of-order-shared"
        } else {
            "out-of-order-fixed"
        };
        let dir = TestDir::new(
            tag,
            2,
            1,
            json!([
                {"index": 201, "title": "Slow", "sentences": sentences(&["wait:release-201"])},
                {"index": 202, "title": "Fast", "sentences": sentences(&["fast"])},
            ]),
        );
        let mut orch = dir.spawn("chapter_ready", shared);

        assert_eq!(orch.next_event()["state"], "running");
        let first_progress = orch.next_event();
        assert_eq!(first_progress["type"], "progress");
        assert_eq!(first_progress["done"], 1);

        let first_ready = orch.next_event();
        assert_eq!(first_ready["type"], "chapter_ready");
        assert_eq!(first_ready["chapter"], 202);
        assert!(
            !dir.0.join("release-201").exists(),
            "chapter 202 must be delivered before chapter 201 is released"
        );

        orch.ack();
        fs::write(dir.0.join("release-201"), "").unwrap();

        let second_progress = orch.next_event();
        assert_eq!(second_progress["type"], "progress");
        assert_eq!(second_progress["done"], 2);

        let second_ready = orch.next_event();
        assert_eq!(second_ready["type"], "chapter_ready");
        assert_eq!(second_ready["chapter"], 201);
        orch.ack();

        let done = orch.next_event();
        assert_eq!(done["type"], "state");
        assert_eq!(done["state"], "done");
        assert!(orch.wait_exit().success());

        let results: Value =
            serde_json::from_slice(&fs::read(dir.0.join("results.json")).unwrap()).unwrap();
        let indices: Vec<_> = results["chapters"]
            .as_array()
            .unwrap()
            .iter()
            .map(|c| c["index"].as_u64().unwrap())
            .collect();
        assert_eq!(indices, [201, 202]);
    }
}

#[test]
fn single_worker_waits_for_ack_before_advancing_and_applies_backpressure() {
    let dir = TestDir::new(
        "single-worker-ack",
        1,
        1,
        json!([
            {"index": 201, "title": "One", "sentences": sentences(&["mark:started-201"])},
            {"index": 202, "title": "Two", "sentences": sentences(&["mark:started-202"])},
            {"index": 203, "title": "Three", "sentences": sentences(&["mark:started-203"])},
        ]),
    );
    let mut orch = dir.spawn("chapter_ready", false);

    assert_eq!(orch.next_event()["state"], "running");
    assert_eq!(orch.next_event()["type"], "progress");
    let ch1 = orch.next_event();
    assert_eq!(ch1["type"], "chapter_ready");
    assert_eq!(ch1["chapter"], 201);
    assert!(dir.0.join("started-201").is_file());

    assert!(
        orch.events
            .recv_timeout(Duration::from_millis(150))
            .is_err(),
        "orchestrator advanced before receiving ok\\n"
    );
    assert!(
        !dir.0.join("started-203").is_file(),
        "worker raced ahead to chapter 203 while chapter 201 ack was pending"
    );

    orch.ack();
    assert_eq!(orch.next_event()["type"], "progress");
    let ch2 = orch.next_event();
    assert_eq!(ch2["type"], "chapter_ready");
    assert_eq!(ch2["chapter"], 202);
    assert!(dir.0.join("started-202").is_file());

    orch.ack();
    assert_eq!(orch.next_event()["type"], "progress");
    let ch3 = orch.next_event();
    assert_eq!(ch3["type"], "chapter_ready");
    assert_eq!(ch3["chapter"], 203);
    assert!(dir.0.join("started-203").is_file());

    orch.ack();
    assert_eq!(orch.next_event()["state"], "done");
    assert!(orch.wait_exit().success());
}

#[test]
fn invalid_or_missing_ack_fails_without_writing_results() {
    for (tag, response) in [("bad-ack", Some(&b"nope\n"[..])), ("eof-ack", None)] {
        let dir = TestDir::new(
            tag,
            1,
            1,
            json!([
                {"index": 201, "title": "One", "sentences": sentences(&["a"])},
                {"index": 202, "title": "Two", "sentences": sentences(&["b"])},
            ]),
        );
        let mut orch = dir.spawn("chapter_ready", false);

        assert_eq!(orch.next_event()["state"], "running");
        assert_eq!(orch.next_event()["type"], "progress");
        assert_eq!(orch.next_event()["type"], "chapter_ready");

        match response {
            Some(bytes) => orch.send_raw(bytes),
            None => orch.close_stdin(),
        }

        let err = orch.next_event();
        assert_eq!(err["type"], "error");
        assert_eq!(err["kind"], "chapter_ready");
        assert!(!orch.wait_exit().success());
        assert!(!dir.0.join("results.json").exists());
    }
}

#[test]
fn chapter_ready_caps_workers_to_available_frame_count() {
    let dir = TestDir::new(
        "cap-workers",
        4,
        2,
        json!([
            {"index": 201, "title": "One", "sentences": sentences(&["a", "b"])},
        ]),
    );
    let mut orch = dir.spawn("record_hello", false);

    assert_eq!(orch.next_event()["state"], "running");
    assert_eq!(orch.next_event()["type"], "progress");
    let ready = orch.next_event();
    assert_eq!(ready["type"], "chapter_ready");
    assert_eq!(ready["chapter"], 201);
    orch.ack();
    assert_eq!(orch.next_event()["state"], "done");
    assert!(orch.wait_exit().success());

    assert!(dir.0.join("hello-0").is_file());
    assert!(
        !dir.0.join("hello-1").exists(),
        "only one batch frame existed; second worker should not have spawned"
    );
}

#[test]
fn all_zero_sentence_chapters_spawn_no_workers_and_emit_ready() {
    let dir = TestDir::new(
        "all-empty",
        2,
        2,
        json!([
            {"index": 201, "title": "Empty A", "sentences": []},
            {"index": 202, "title": "Empty B", "sentences": []},
        ]),
    );
    let mut orch = dir.spawn("record_hello", false);

    assert_eq!(orch.next_event()["state"], "running");
    let first = orch.next_event();
    assert_eq!(first["type"], "chapter_ready");
    assert_eq!(first["chapter"], 201);
    orch.ack();

    let second = orch.next_event();
    assert_eq!(second["type"], "chapter_ready");
    assert_eq!(second["chapter"], 202);
    orch.ack();

    assert_eq!(orch.next_event()["state"], "done");
    assert!(orch.wait_exit().success());
    assert!(
        !dir.0.join("hello-0").exists(),
        "zero frames available; no worker should have spawned"
    );
    let results: Value =
        serde_json::from_slice(&fs::read(dir.0.join("results.json")).unwrap()).unwrap();
    assert_eq!(results["chapters"].as_array().unwrap().len(), 2);
}
