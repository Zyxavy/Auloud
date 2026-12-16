//! Test double for scribe/worker.py: speaks the orchestrator protocol on stdin/stdout.
//! Built only for the scribe-orchestrator tests; it ignores the worker.py path and flags it is given.
use serde_json::{json, Value};
use std::fs;
use std::io::{self, ErrorKind, Read, Write};
use std::path::Path;
use std::thread;
use std::time::{Duration, Instant};

fn read_frame(input: &mut impl Read) -> io::Result<Option<Value>> {
    let mut header = [0u8; 4];
    match input.read_exact(&mut header) {
        Ok(()) => {}
        Err(e) if e.kind() == ErrorKind::UnexpectedEof => return Ok(None),
        Err(e) => return Err(e),
    }
    let mut payload = vec![0u8; u32::from_le_bytes(header) as usize];
    input.read_exact(&mut payload)?;
    serde_json::from_slice(&payload)
        .map(Some)
        .map_err(io::Error::other)
}

fn write_frame(out: &mut impl Write, frame: &Value) -> io::Result<()> {
    let raw = serde_json::to_vec(frame).map_err(io::Error::other)?;
    out.write_all(&(raw.len() as u32).to_le_bytes())?;
    out.write_all(&raw)?;
    out.flush()
}

fn wait_for(marker: &str) -> io::Result<()> {
    let deadline = Instant::now() + Duration::from_secs(8);
    while !Path::new(marker).is_file() {
        if Instant::now() >= deadline {
            return Err(io::Error::new(
                ErrorKind::TimedOut,
                format!("waiting for {marker}"),
            ));
        }
        thread::sleep(Duration::from_millis(10));
    }
    Ok(())
}

fn stall(marker: &str) -> io::Result<()> {
    fs::write(marker, "")?;
    // Outlast the test deadline, with an exit if the orchestrator fails to kill us.
    thread::sleep(Duration::from_secs(15));
    Ok(())
}

fn batch_error(out: &mut impl Write, frame: &Value, message: &str) -> io::Result<()> {
    write_frame(
        out,
        &json!({"v": 1, "id": frame["id"], "type": "batch_error",
                "batch_id": frame["batch_id"], "kind": "synthesis",
                "message": message, "retryable": false}),
    )
}

fn main() -> io::Result<()> {
    let stdin = io::stdin();
    let mut input = stdin.lock();
    let stdout = io::stdout();
    let mut out = stdout.lock();
    let mode = std::env::var("FAKE_WORKER_MODE").unwrap_or_default();
    let mut worker = String::new();
    while let Some(frame) = read_frame(&mut input)? {
        let id = frame["id"].as_str().unwrap_or_default();
        match frame["type"].as_str() {
            Some("hello") => {
                worker = id.strip_prefix("hello-").unwrap_or_default().to_owned();
                if mode == "record_hello" {
                    fs::write(format!("hello-{worker}"), "")?;
                }
                let reply_id = if mode == "wrong_ready_id" {
                    "wrong-ready-id"
                } else {
                    id
                };
                write_frame(
                    &mut out,
                    &json!({"v": 1, "id": reply_id, "type": "ready", "providers": ["CPUExecutionProvider"],
                            "model_hash": "fake", "rss_mb": 0}),
                )?;
            }
            Some("synth_batch") if mode == "exit_mid_batch" => return Ok(()),
            Some("synth_batch") => {
                let item = &frame["items"][0];
                match (mode.as_str(), item["text"].as_str()) {
                    ("uneven", _) => {
                        fs::write(format!("batch-{}", item["index"]), &worker)?;
                        if worker == "0" {
                            fs::write("slow-started", "")?;
                            wait_for("fast-last")?;
                        } else {
                            wait_for("slow-started")?;
                            if item["text"] == "last" {
                                fs::write("fast-last", "")?;
                            }
                        }
                    }
                    ("fail_stalled_peer", Some("stall")) => return stall("peer-stalled"),
                    ("fail_stalled_peer", Some("fail")) => {
                        wait_for("peer-stalled")?;
                        batch_error(&mut out, &frame, "synthetic worker failure")?;
                        continue;
                    }
                    ("oom", Some("oom")) => {
                        batch_error(&mut out, &frame, "CUDA out of memory (simulated)")?;
                        continue;
                    }
                    ("chapter_ready", Some(text)) => {
                        if let Some(marker) = text.strip_prefix("wait:") {
                            wait_for(marker)?;
                        } else if let Some(marker) = text.strip_prefix("mark:") {
                            fs::write(marker, "")?;
                        }
                    }
                    _ => {}
                }
                let results: Vec<Value> = frame["items"]
                    .as_array()
                    .map(|items| {
                        items
                            .iter()
                            .map(|item| {
                                json!({
                                    "index": item["index"],
                                    "cache_key": format!("fake-{}", item["index"]),
                                    "cache_hit": false,
                                    "audio_path": "",
                                    "duration_ms": 1000,
                                    "sample_rate": 24000
                                })
                            })
                            .collect()
                    })
                    .unwrap_or_default();
                write_frame(
                    &mut out,
                    &json!({"v": 1, "id": id, "type": "batch_done",
                            "batch_id": frame["batch_id"], "results": results}),
                )?;
            }
            Some("shutdown") if mode == "ignore_shutdown" => {
                return stall(&format!("ignoring-shutdown-{worker}"));
            }
            Some("shutdown") => break,
            _ => {}
        }
    }
    Ok(())
}
