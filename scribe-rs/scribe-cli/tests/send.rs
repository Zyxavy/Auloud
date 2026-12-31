// SPDX-License-Identifier: AGPL-3.0-or-later
use serde_json::{json, Value};
use std::{
    io::{BufRead, BufReader, Read, Write},
    net::TcpListener,
    process::{Command, Stdio},
};

fn run(args: &[&str], input: &str) -> Value {
    let mut child = Command::new(env!("CARGO_BIN_EXE_scribe-rs"))
        .args(["send", "--json", "--bundle", "tests/fixture", "--address"])
        .args(args)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    child
        .stdin
        .take()
        .unwrap()
        .write_all(input.as_bytes())
        .unwrap();
    let output = child.wait_with_output().unwrap();
    assert!(output.stderr.is_empty(), "{output:?}");
    let reply: Value = serde_json::from_slice(&output.stdout).unwrap();
    assert_eq!(reply["ok"], output.status.success());
    reply
}

#[test]
fn rejects_invalid_stdin_and_argument_secrets() {
    for input in [
        "",
        "12345",
        "0123456",
        " 012345",
        "012345\n9",
        "１２３４５６",
        "012345\r",
    ] {
        assert_eq!(
            run(&["127.0.0.1", "--pairing-code-stdin"], input),
            json!({"ok":false,"error":"Expected six ASCII digits on stdin"})
        );
    }
    for extra in [
        vec![],
        vec!["--pairing-code=012345"],
        vec!["--pairing-code-stdin", "012345"],
        vec!["--port", "999999"],
    ] {
        let mut args = vec!["127.0.0.1"];
        args.extend(extra);
        assert_eq!(
            run(&args, ""),
            json!({"ok":false,"error":"Invalid send arguments"})
        );
    }
}

#[test]
fn sends_code_in_header_and_only_reports_receipt_status() {
    for (index, status) in ["received", "duplicate", "updated", "failed", "wrong-book"]
        .iter()
        .enumerate()
    {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let server = std::thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            let mut reader = BufReader::new(&socket);
            let mut length = None;
            let mut headers = String::new();
            loop {
                let mut line = String::new();
                assert_ne!(reader.read_line(&mut line).unwrap(), 0);
                if line == "\r\n" {
                    break;
                }
                let line = line.to_ascii_lowercase();
                if let Some(value) = line.strip_prefix("content-length:") {
                    length = Some(value.trim().parse::<usize>().unwrap());
                }
                headers.push_str(&line);
            }
            assert!(headers.starts_with("post /bundle "));
            assert!(headers.contains("x-pairing-code: 012345\r\n"));
            reader.read_exact(&mut vec![0; length.unwrap()]).unwrap();
            let body = json!({"ok": index != 3, "duplicate":index==1,"updated":index==2,
                "bookId": if index == 4 { "other" } else { "test-book" },
                "title":"echo 012345","error":"echo 012345"})
            .to_string();
            write!(
                socket,
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\n\r\n{body}",
                body.len()
            )
            .unwrap();
        });
        let reply = if index == 0 {
            run(
                &[
                    "127.0.0.1",
                    "--port",
                    &addr.port().to_string(),
                    "--pairing-code-stdin",
                ],
                "012345",
            )
        } else {
            run(&[&addr.to_string(), "--pairing-code-stdin"], "012345\r\n")
        };
        if index == 4 {
            assert_eq!(
                reply,
                json!({"ok":false,"error":"Tablet reported a different audiobook"})
            );
        } else if index == 3 {
            assert_eq!(reply, json!({"ok":false,"error":"Bundle transfer failed"}));
        } else {
            assert_eq!(reply, json!({"ok":true,"status":status}));
        }
        server.join().unwrap();
    }
}
