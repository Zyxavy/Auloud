//! End-to-end dispatch tests with the real orchestrator and the shared fake worker.
use serde_json::{json, Value};
use std::fs;
use std::path::PathBuf;
use std::process::{Command, Output};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

struct TestRun(PathBuf);

impl TestRun {
    fn new(tag: &str, sentences: &[&str]) -> Self {
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!(
            "scribe-dispatch-{tag}-{}-{nonce}",
            std::process::id()
        ));
        fs::create_dir(&dir).unwrap();
        let run = Self(dir);
        let sentences: Vec<_> = sentences
            .iter()
            .enumerate()
            .map(|(sid, text)| json!({"sid": sid, "text": text, "voice": "fake", "speed": 1.0}))
            .collect();
        let manifest = json!({
            "v": 1, "book_id": "integration", "models_dir": "models", "device": "cpu",
            "cache_dir": "cache", "workers": 2, "batch_size": 1,
            "chapters": [{ "index": 1, "title": "Test", "sentences": sentences }]
        });
        fs::write(run.0.join("worker.py"), "").unwrap();
        fs::write(run.0.join("manifest.json"), manifest.to_string()).unwrap();
        run
    }

    fn output(&self, mode: &str, shared: bool) -> Output {
        let mut command = Command::new(env!("CARGO_BIN_EXE_scribe-orchestrator"));
        command
            .arg("--manifest")
            .arg(self.0.join("manifest.json"))
            .arg("--python")
            .arg(env!("CARGO_BIN_EXE_fake-worker"))
            .arg("--worker-dir")
            .arg(&self.0)
            .args(["--log-level", "warn"])
            .env("FAKE_WORKER_MODE", mode)
            .env_remove("SCRIBE_DISPATCH");
        if shared {
            command.env("SCRIBE_DISPATCH", "shared");
        }
        command.output().unwrap()
    }
}

impl Drop for TestRun {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn assert_error(output: Output, kind: &str, message: &str) {
    let stdout = String::from_utf8_lossy(&output.stdout);
    assert!(!output.status.success(), "{stdout}");
    assert!(
        stdout.lines().any(|line| {
            let event: Value = serde_json::from_str(line).unwrap();
            event["type"] == "error"
                && event["kind"] == kind
                && event["message"].as_str().unwrap().contains(message)
        }),
        "{stdout}"
    );
}

#[test]
fn shared_dispatch_load_balances_uneven_batches_and_preserves_result_order() {
    for shared in [false, true] {
        let run = TestRun::new(
            "uneven",
            &[
                "one", "two", "three", "four", "five", "six", "seven", "last",
            ],
        );
        let out = run.output("uneven", shared);
        assert!(
            out.status.success(),
            "{}\n{}",
            String::from_utf8_lossy(&out.stdout),
            String::from_utf8_lossy(&out.stderr)
        );
        let results: Value =
            serde_json::from_slice(&fs::read(run.0.join("results.json")).unwrap()).unwrap();
        let indices: Vec<_> = results["chapters"][0]["results"]
            .as_array()
            .unwrap()
            .iter()
            .map(|r| r["index"].as_u64().unwrap())
            .collect();
        assert_eq!(indices, [0, 1, 2, 3, 4, 5, 6, 7]);

        let workers: Vec<_> = (0..8)
            .map(|index| fs::read_to_string(run.0.join(format!("batch-{index}"))).unwrap())
            .collect();
        if shared {
            assert!(workers[..2] == ["0", "1"] || workers[..2] == ["1", "0"]);
            assert_eq!(workers[2..], ["1"; 6]);
        } else {
            assert_eq!(workers, ["0", "1", "0", "1", "0", "1", "0", "1"]);
        }
    }
}

#[test]
fn ready_reply_must_echo_the_hello_id() {
    let out = TestRun::new("ready-id", &["unused"]).output("wrong_ready_id", true);
    assert_error(
        out,
        "handshake",
        r#"sent Ready with id "wrong-ready-id", expected "hello-0""#,
    );
}

#[test]
fn worker_error_cancels_a_stalled_peer() {
    let run = TestRun::new("cancel", &["fail", "stall", "later", "last"]);
    let start = Instant::now();
    assert_error(
        run.output("fail_stalled_peer", true),
        "worker",
        "synthetic worker failure",
    );
    assert!(run.0.join("peer-stalled").is_file());
    assert!(!run.0.join("results.json").exists());
    assert!(
        start.elapsed() < Duration::from_secs(8),
        "stalled worker was not cancelled"
    );
}

#[test]
fn simulated_gpu_oom_is_reported_as_a_worker_error() {
    let out = TestRun::new("oom", &["oom", "unstarted"]).output("oom", true);
    assert_error(out, "worker", "CUDA out of memory (simulated)");
}

#[test]
fn ignoring_shutdown_peer_is_reaped_with_a_bounded_wait() {
    let run = TestRun::new("shutdown", &["done"]);
    let start = Instant::now();
    let out = run.output("ignore_shutdown", true);
    let stderr = String::from_utf8_lossy(&out.stderr);
    assert!(out.status.success(), "{stderr}");
    for worker in 0..2 {
        assert!(run.0.join(format!("ignoring-shutdown-{worker}")).is_file());
        assert!(
            stderr.contains(&format!("worker {worker} did not exit after Shutdown")),
            "{stderr}"
        );
    }
    assert!(run.0.join("results.json").is_file());
    assert!(
        start.elapsed() < Duration::from_secs(6),
        "shutdown did not finish within six seconds"
    );
}
