// SPDX-License-Identifier: AGPL-3.0-or-later
//! Slice 20 TR1 (PC half): push a rendered bundle to the tablet receiver.
//!
//! A send runs on its own thread so the UI never blocks while zipping or
//! uploading hundreds of megabytes: [`Sender::begin`] snapshots its inputs
//! and spawns the worker, [`Sender::poll`] drains [`SendEvent`]s (call it
//! every frame).
//! Wire shape (tablet contract, see the `receive` package on the Player):
//! `POST http://<ip>:8089/bundle` as multipart with the zip in the file
//! part named `bundle`, plus `X-Pairing-Code` and `X-Sha256` headers. The
//! zip holds the bundle *contents* at top level with `/` separators and
//! `Stored` (no) compression: chapter MP3s do not compress, so deflate
//! would burn CPU for nothing.

use std::io::{Read, Write};
use std::net::{Ipv4Addr, SocketAddrV4, UdpSocket};
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver};
use std::time::{Duration, Instant};

/// Multipart file part name the tablet reads.
pub const TABLET_PART: &str = "bundle";
/// Fixed LAN port the tablet listens on (shown on its Receive screen).
pub const DEFAULT_PORT: u16 = 8089;

#[derive(Debug, serde::Serialize)]
pub struct Tablet {
    pub address: String,
    pub port: u16,
    pub device_name: String,
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct Advertisement {
    service: String,
    port: u16,
    device_name: String,
}

fn advertisement(bytes: &[u8]) -> Option<Advertisement> {
    // Serde also accepts positional arrays for structs.
    if bytes.len() > 1024 || !bytes.trim_ascii_start().starts_with(b"{") {
        return None;
    }
    let reply: Advertisement = serde_json::from_slice(bytes).ok()?;
    let name = &reply.device_name;
    (reply.service == "AULOUD-RECEIVE-V1"
        && reply.port != 0
        && name.len() <= 64
        && name.trim() == name
        && name.chars().any(char::is_alphanumeric)
        && name
            .chars()
            .all(|c| c.is_alphanumeric() || " ._-+()".contains(c)))
    .then_some(reply)
}

pub fn discover_tablets(timeout: Duration) -> std::io::Result<Vec<Tablet>> {
    discover_at(
        SocketAddrV4::new(Ipv4Addr::BROADCAST, DEFAULT_PORT),
        timeout,
    )
}

fn discover_at(target: SocketAddrV4, timeout: Duration) -> std::io::Result<Vec<Tablet>> {
    use std::io::ErrorKind;

    let mut tablets: Vec<Tablet> = Vec::new();
    if timeout.is_zero() {
        return Ok(tablets);
    }
    let timeout = timeout.min(Duration::from_secs(5));
    let deadline = Instant::now() + timeout;
    let socket = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0))?;
    socket.set_broadcast(true)?;
    socket.set_write_timeout(Some(timeout))?;
    socket.send_to(b"AULOUD-DISCOVER-V1", target)?;
    // Receive whole datagrams so oversized packets don't abort the scan on Windows.
    let mut buffer = vec![0; 65535];
    while tablets.len() < 32 {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            break;
        }
        socket.set_read_timeout(Some(remaining))?;
        let (len, sender) = match socket.recv_from(&mut buffer) {
            Ok(packet) => packet,
            Err(e) if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => break,
            Err(e) => return Err(e),
        };
        let Some(reply) = advertisement(&buffer[..len]) else {
            continue;
        };
        let address = sender.ip().to_string();
        if !tablets
            .iter()
            .any(|t| t.address == address && t.port == reply.port)
        {
            tablets.push(Tablet {
                address,
                port: reply.port,
                device_name: reply.device_name,
            });
        }
    }
    Ok(tablets)
}

/// Events from the send thread (drained by [`Sender::poll`]).
pub enum SendEvent {
    Phase(String),
    Done(SendOutcome),
}

/// Terminal send result (rendered by the send section, never a traceback).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SendOutcome {
    Sent {
        book_id: String,
        title: String,
        status: ReceiveStatus,
    },
    Failed(String),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize)]
#[serde(rename_all = "lowercase")]
pub enum ReceiveStatus {
    Received,
    Updated,
    #[serde(rename = "duplicate")]
    AlreadyInstalled,
}

impl ReceiveStatus {
    pub fn message(self, title: &str) -> String {
        match self {
            Self::Received => format!("Received {title}. Open it in the tablet library."),
            Self::Updated => format!("Updated {title} on the tablet."),
            Self::AlreadyInstalled => format!("Already on tablet: {title}"),
        }
    }
}

/// Tablet reply body (`ok` plus file-and-rule `error` on failure; field
/// names are the tablet's camelCase wire shape).
#[derive(Debug, Clone, serde::Deserialize)]
pub struct SendReply {
    #[serde(default)]
    pub ok: bool,
    #[serde(default)]
    pub error: Option<String>,
    #[serde(default, rename = "bookId")]
    pub book_id: Option<String>,
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub duplicate: bool,
    #[serde(default)]
    pub updated: bool,
}

/// Send-thread state owned by the App (the ip/code fields survive book
/// switches; phase and outcome reset per send).
#[derive(Default)]
pub struct Sender {
    /// Tablet address, remembered across books.
    pub ip: String,
    /// Pairing code, remembered across books.
    pub code: String,
    rx: Option<Receiver<SendEvent>>,
    /// Current phase text while busy (`None` when idle or settled).
    pub phase: Option<String>,
    /// Last terminal outcome (`None` until the first send settles).
    pub outcome: Option<SendOutcome>,
}

impl Sender {
    /// True while a send thread owns the channel.
    pub fn busy(&self) -> bool {
        self.rx.is_some()
    }

    /// Snapshot the inputs and spawn the send thread (no-op while busy).
    pub fn begin(&mut self, bundle_dir: PathBuf, ip: String, port: u16, code: String) {
        if self.busy() {
            return;
        }
        self.ip = ip.clone();
        self.code = code.clone();
        let (tx, rx) = mpsc::channel();
        self.rx = Some(rx);
        self.phase = Some("Zipping…".to_owned());
        self.outcome = None;
        std::thread::spawn(move || {
            let outcome = send_bundle(&bundle_dir, &ip, port, &code, |phase| {
                tx.send(SendEvent::Phase(phase)).ok();
            });
            drop(code);
            tx.send(SendEvent::Done(outcome)).ok();
        });
    }

    /// Drain finished events (call every frame; never blocks).
    pub fn poll(&mut self) {
        let mut settled = false;
        if let Some(rx) = &self.rx {
            while let Ok(event) = rx.try_recv() {
                match event {
                    SendEvent::Phase(text) => self.phase = Some(text),
                    SendEvent::Done(outcome) => {
                        self.outcome = Some(outcome);
                        self.phase = None;
                        settled = true;
                    }
                }
            }
        }
        if settled {
            self.rx = None;
        }
    }
}

/// `http://<ip>:<port>/bundle` from a bare address (no scheme, path or
/// userinfo; the tablet screen shows exactly what to type). A trailing
/// `:port` on the address wins over `port`.
///
/// # Errors
///
/// Returns a human sentence when the address is blank or shaped wrong.
pub fn bundle_url(ip: &str, port: u16) -> Result<String, String> {
    let address = ip.trim().trim_end_matches('/');
    let address = address.strip_prefix("http://").unwrap_or(address);
    if address.is_empty()
        || address.contains(char::is_whitespace)
        || address.contains('/')
        || address.contains('@')
        || address.contains("://")
    {
        return Err(
            "tablet address must be a bare IP or hostname (no scheme, path, or userinfo)"
                .to_owned(),
        );
    }
    let (host, port) = match address.split_once(':') {
        None => (address, port),
        Some((host, tail)) if !tail.contains(':') => {
            let typed: u16 = tail.parse().map_err(|_| {
                "tablet port must be a number (or leave it off for 8089)".to_owned()
            })?;
            if host.is_empty() {
                return Err("tablet address must be a bare IP or hostname".to_owned());
            }
            (host, typed)
        }
        Some(_) => {
            return Err("tablet address must be IPv4 or a hostname (no IPv6)".to_owned());
        }
    };
    Ok(format!("http://{host}:{port}/bundle"))
}

/// Zip a bundle dir into `dst` (contents at top level, `/` separators,
/// `Stored` compression, entries sorted for determinism).
///
/// # Errors
///
/// Returns the `io` error when the walk, read or write fails.
pub fn zip_bundle_dir(src: &Path, dst: &Path) -> std::io::Result<u64> {
    zip_bundle_dir_checked(src, dst, &AtomicBool::new(false))
}

fn zip_bundle_dir_checked(src: &Path, dst: &Path, cancel: &AtomicBool) -> std::io::Result<u64> {
    let src = src.canonicalize()?;
    let mut names = Vec::new();
    collect_files(&src, &src, &mut names, cancel)?;
    names.sort();
    let file = std::fs::File::create(dst)?;
    let mut zip = zip::ZipWriter::new(file);
    let options =
        zip::write::SimpleFileOptions::default().compression_method(zip::CompressionMethod::Stored);
    let mut buffer = vec![0u8; 8192];
    for relative in &names {
        let full = src.join(relative);
        zip.start_file(relative.replace('\\', "/"), options)?;
        let mut input = std::fs::File::open(&full)?;
        loop {
            check_cancel(cancel)?;
            let read = input.read(&mut buffer)?;
            if read == 0 {
                break;
            }
            zip.write_all(&buffer[..read])?;
        }
    }
    zip.finish()?;
    Ok(std::fs::metadata(dst)?.len())
}

fn collect_files(
    base: &Path,
    dir: &Path,
    out: &mut Vec<String>,
    cancel: &AtomicBool,
) -> std::io::Result<()> {
    for entry in std::fs::read_dir(dir)? {
        check_cancel(cancel)?;
        let entry = entry?;
        let path = entry.path();
        // Windows junctions can redirect a directory without being symlinks.
        if path.canonicalize()? != path {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidInput,
                "bundle contains a linked or escaping path",
            ));
        }
        if path.is_dir() {
            collect_files(base, &path, out, cancel)?;
        } else if path.is_file() {
            let relative = path.strip_prefix(base).map_err(|_| {
                std::io::Error::new(
                    std::io::ErrorKind::InvalidInput,
                    "bundle path escapes its dir",
                )
            })?;
            let mut name = String::new();
            for component in relative.components() {
                match component {
                    Component::Normal(part) => {
                        if !name.is_empty() {
                            name.push('/');
                        }
                        name.push_str(&part.to_string_lossy());
                    }
                    _ => {
                        return Err(std::io::Error::new(
                            std::io::ErrorKind::InvalidInput,
                            "bundle path escapes its dir",
                        ))
                    }
                }
            }
            if !name.is_empty() {
                out.push(name);
            }
        }
    }
    Ok(())
}

/// Streaming sha256 of a file as lowercase hex.
///
/// # Errors
///
/// Returns the `io` error when the file cannot be read.
pub fn sha256_file(path: &Path) -> std::io::Result<String> {
    sha256_file_checked(path, &AtomicBool::new(false))
}

fn sha256_file_checked(path: &Path, cancel: &AtomicBool) -> std::io::Result<String> {
    use sha2::Digest as _;
    let mut digest = sha2::Sha256::new();
    let mut input = std::fs::File::open(path)?;
    let mut buffer = vec![0u8; 8192];
    loop {
        check_cancel(cancel)?;
        let read = input.read(&mut buffer)?;
        if read == 0 {
            break;
        }
        digest.update(&buffer[..read]);
    }
    Ok(format!("{:x}", digest.finalize()))
}

/// Map an HTTP status plus body to the terminal outcome (pure; the
/// tablet's file-and-rule `error` passes through verbatim).
pub fn parse_send_response(status: u16, body: &str) -> SendOutcome {
    match status {
        200 => match serde_json::from_str::<SendReply>(body) {
            Ok(reply) if reply.ok => SendOutcome::Sent {
                book_id: reply.book_id.unwrap_or_default(),
                title: reply.title.unwrap_or_default(),
                status: match (reply.duplicate, reply.updated) {
                    (true, _) => ReceiveStatus::AlreadyInstalled,
                    (false, true) => ReceiveStatus::Updated,
                    (false, false) => ReceiveStatus::Received,
                },
            },
            Ok(reply) => SendOutcome::Failed(
                reply
                    .error
                    .unwrap_or_else(|| "tablet refused without detail".to_owned()),
            ),
            Err(_) => SendOutcome::Failed("tablet answered 200 with an unreadable body".to_owned()),
        },
        403 => SendOutcome::Failed("wrong pairing code (check the tablet screen)".to_owned()),
        413 => SendOutcome::Failed(
            "The book exceeds the tablet's 1 GiB Wi-Fi limit. Choose fewer chapters, make compact audio, or copy by USB.".to_owned(),
        ),
        429 => SendOutcome::Failed(
            "Too many incorrect codes. Close and reopen Receive on the tablet, then enter the new code.".to_owned(),
        ),
        507 => SendOutcome::Failed(
            "Free space on the tablet and in the books folder. You can also choose fewer chapters or make compact audio.".to_owned(),
        ),
        409 => SendOutcome::Failed("hash mismatch in transit (resend the bundle)".to_owned()),
        400 => match serde_json::from_str::<SendReply>(body) {
            Ok(reply) => SendOutcome::Failed(
                reply
                    .error
                    .unwrap_or_else(|| "tablet rejected the bundle".to_owned()),
            ),
            Err(_) => SendOutcome::Failed(format!("tablet rejected the bundle: {}", snippet(body))),
        },
        other => SendOutcome::Failed(format!("tablet answered {other}: {}", snippet(body))),
    }
}

fn snippet(body: &str) -> String {
    body.chars().take(200).collect()
}

/// Zip, hash and send on a blocking worker. Reports phases without credentials.
pub fn send_bundle(
    bundle_dir: &Path,
    ip: &str,
    port: u16,
    code: &str,
    phase: impl Fn(String),
) -> SendOutcome {
    send_cancellable(bundle_dir, ip, port, code, &AtomicBool::new(false), phase)
}

fn check_cancel(cancel: &AtomicBool) -> std::io::Result<()> {
    if cancel.load(Ordering::Relaxed) {
        return Err(std::io::Error::other("Wi-Fi send cancelled"));
    }
    Ok(())
}

/// Cancellation is cooperative until the upload finishes.
pub fn send_cancellable(
    bundle_dir: &Path,
    ip: &str,
    port: u16,
    code: &str,
    cancel: &AtomicBool,
    phase: impl Fn(String),
) -> SendOutcome {
    let url = match bundle_url(ip, port) {
        Ok(url) => url,
        Err(detail) => return SendOutcome::Failed(detail),
    };
    if code.len() != 6 || !code.bytes().all(|byte| byte.is_ascii_digit()) {
        return SendOutcome::Failed("enter the six-digit pairing code from the tablet".to_owned());
    }
    let zip_path = std::env::temp_dir().join(format!(
        "auloud-send-{}-{}.zip",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|elapsed| elapsed.as_nanos())
            .unwrap_or(0)
    ));
    phase("Zipping bundle…".to_owned());
    let outcome = (|| {
        let bytes = zip_bundle_dir_checked(bundle_dir, &zip_path, cancel)
            .map_err(|err| format!("cannot zip bundle: {err}"))?;
        phase("Checking bundle hash…".to_owned());
        let hex = sha256_file_checked(&zip_path, cancel)
            .map_err(|err| format!("cannot hash bundle: {err}"))?;
        phase(format!("Sending {}…", human_bytes(bytes)));
        Ok(push_zip(&url, code, &hex, &zip_path, bytes, cancel, &phase))
    })();
    std::fs::remove_file(&zip_path).ok();
    if cancel.load(Ordering::Relaxed) && !matches!(outcome, Ok(SendOutcome::Sent { .. })) {
        return SendOutcome::Failed("Wi-Fi send cancelled".into());
    }
    redact_code(outcome.unwrap_or_else(SendOutcome::Failed), code)
}

fn redact_code(outcome: SendOutcome, code: &str) -> SendOutcome {
    let redact = |text: String| text.replace(code, "[redacted]");
    match outcome {
        SendOutcome::Failed(message) => SendOutcome::Failed(redact(message)),
        SendOutcome::Sent {
            book_id,
            title,
            status,
        } => SendOutcome::Sent {
            book_id: redact(book_id),
            title: redact(title),
            status,
        },
    }
}

struct Upload<'a, R> {
    body: R,
    cancel: &'a AtomicBool,
    phase: &'a dyn Fn(String),
    sent: u64,
    total: u64,
    reported: u64,
}

impl<R: Read> Read for Upload<'_, R> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        check_cancel(self.cancel)?;
        let n = self.body.read(buf)?;
        self.sent += n as u64;
        if n > 0
            && (self.sent == self.total
                || self.sent - self.reported >= 262144
                || self.reported == 0)
        {
            self.reported = self.sent;
            (self.phase)(format!("Sending {} of {} bytes", self.sent, self.total));
            if self.sent == self.total {
                (self.phase)("Waiting for tablet confirmation".into());
            }
        }
        Ok(n)
    }
}

fn push_zip(
    url: &str,
    code: &str,
    hex: &str,
    zip_path: &Path,
    bytes: u64,
    cancel: &AtomicBool,
    phase: &dyn Fn(String),
) -> SendOutcome {
    let file = match std::fs::File::open(zip_path) {
        Ok(file) => file,
        Err(err) => return SendOutcome::Failed(format!("cannot stage upload: {err}")),
    };
    let boundary = format!("auloud-{}", &hex[..32]);
    let head = format!("--{boundary}\r\nContent-Disposition: form-data; name=\"{TABLET_PART}\"; filename=\"bundle.zip\"\r\nContent-Type: application/zip\r\n\r\n");
    let tail = format!("\r\n--{boundary}--\r\n");
    let total = bytes + (head.len() + tail.len()) as u64;
    let mut upload = Upload {
        body: head.as_bytes().chain(file).chain(tail.as_bytes()),
        cancel,
        phase,
        sent: 0,
        total,
        reported: 0,
    };
    let agent = make_http_agent(true);
    let response = agent
        .post(url)
        .header("X-Pairing-Code", code)
        .header("X-Sha256", hex)
        .header(
            "Content-Type",
            format!("multipart/form-data; boundary={boundary}"),
        )
        .header("Content-Length", total.to_string())
        .send(ureq::SendBody::from_reader(&mut upload));
    match response {
        Ok(response) => {
            let status = response.status().as_u16();
            let body = response.into_body().read_to_string().unwrap_or_default();
            let body = body.replace(code, "[redacted]");
            parse_send_response(status, &body)
        }
        Err(err) => SendOutcome::Failed(format!("cannot reach tablet: {err}")),
    }
}

/// Shared HTTP agent (long transfers need a ceiling, never infinity:
/// thirty generous minutes, so true stalls fail loudly instead of
/// hanging the worker thread — and its UI button — forever).
pub fn http_agent() -> ureq::Agent {
    make_http_agent(false)
}

fn make_http_agent(tablet: bool) -> ureq::Agent {
    let config = ureq::config::Config::builder()
        .http_status_as_error(false)
        .max_idle_age(std::time::Duration::from_secs(2))
        .timeout_global(Some(std::time::Duration::from_secs(30 * 60)));
    // Never forward the pairing header through an HTTP proxy or redirect.
    let config = if tablet {
        config.proxy(None).max_redirects(0)
    } else {
        config
    };
    ureq::Agent::new_with_config(config.build())
}

/// `128 MB` style sizes for the sending phase (one decimal, no fake percent).
pub fn human_bytes(bytes: u64) -> String {
    const UNITS: &[&str] = &["B", "KB", "MB", "GB"];
    let mut value = bytes as f64;
    let mut unit = 0;
    while value >= 1024.0 && unit + 1 < UNITS.len() {
        value /= 1024.0;
        unit += 1;
    }
    if unit == 0 {
        format!("{} {}", bytes, UNITS[unit])
    } else {
        format!("{value:.1} {}", UNITS[unit])
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn scan_loopback(replies: Vec<String>) -> Vec<Tablet> {
        let socket = UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        socket
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let target = SocketAddrV4::new(Ipv4Addr::LOCALHOST, socket.local_addr().unwrap().port());
        let worker = std::thread::spawn(move || {
            let mut probe = [0; 128];
            let (len, peer) = socket.recv_from(&mut probe).unwrap();
            assert_eq!(&probe[..len], b"AULOUD-DISCOVER-V1");
            for reply in replies {
                socket.send_to(reply.as_bytes(), peer).unwrap();
            }
        });
        let tablets = discover_at(target, Duration::from_millis(300)).unwrap();
        worker.join().unwrap();
        tablets
    }

    #[test]
    fn discovery_uses_sender_ip_and_distinct_advertised_ports() {
        let valid = r#"{"service":"AULOUD-RECEIVE-V1","port":8089,"device_name":"Tab S9+"}"#;
        let tablets = scan_loopback(vec![
            "x".repeat(4096),
            "bad json".into(),
            valid.replace("V1", "V2"),
            valid.replace("8089", "0"),
            valid.replace("8089", "65536"),
            valid.replace("{", r#"{"address":"example.org","#),
            valid.replace("Tab S9+", "<script>"),
            valid.replace("Tab S9+", "Tab\u{202e}"),
            valid.replace("Tab S9+", "   "),
            valid.replace("Tab S9+", &"a".repeat(65)),
            r#"["AULOUD-RECEIVE-V1",8089,"Tab"]"#.into(),
            valid.into(),
            valid.replace("Tab S9+", "Other"),
            valid.replace("8089", "8090"),
        ]);
        assert_eq!(
            serde_json::to_value(tablets).unwrap(),
            serde_json::json!([
                {"address":"127.0.0.1","port":8089,"device_name":"Tab S9+"},
                {"address":"127.0.0.1","port":8090,"device_name":"Tab S9+"}
            ])
        );
    }

    #[test]
    fn discovery_limits_results_and_handles_silence() {
        assert!(scan_loopback(vec![]).is_empty());
        let replies = (1..=40)
            .map(|port| {
                serde_json::json!({
                    "service":"AULOUD-RECEIVE-V1","port":port,"device_name":"Tab"
                })
                .to_string()
            })
            .collect();
        assert_eq!(scan_loopback(replies).len(), 32);
    }

    #[test]
    fn urls_from_bare_addresses() {
        assert_eq!(
            bundle_url("192.168.1.5", 8089),
            Ok("http://192.168.1.5:8089/bundle".to_owned())
        );
        assert_eq!(
            bundle_url("  192.168.1.5/ ", 1),
            Ok("http://192.168.1.5:1/bundle".to_owned())
        );
        assert_eq!(
            bundle_url("http://192.168.1.5", 8089),
            Ok("http://192.168.1.5:8089/bundle".to_owned())
        );
        assert_eq!(
            bundle_url("192.168.1.5:1234", 8089),
            Ok("http://192.168.1.5:1234/bundle".to_owned())
        );
    }

    #[test]
    fn urls_reject_shaped_wrong() {
        for bad in [
            "",
            "   ",
            "a b",
            "host/path",
            "user@host",
            "https://host",
            "http://",
            "host:notaport",
            ":8089",
            "1:2:3",
        ] {
            assert!(bundle_url(bad, 8089).is_err(), "{bad:?} must fail");
        }
    }

    #[test]
    fn zip_round_trips_contents() {
        let root = std::env::temp_dir().join(format!(
            "auloud-send-test-{}",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|e| e.as_nanos())
                .unwrap_or(0)
        ));
        let bundle = root.join("book");
        std::fs::create_dir_all(bundle.join("text")).unwrap();
        std::fs::write(bundle.join("manifest.json"), "{}").unwrap();
        std::fs::write(bundle.join("text").join("ch001.json"), "[]").unwrap();
        let zip_path = root.join("out.zip");
        let bytes = zip_bundle_dir(&bundle, &zip_path).unwrap();
        assert!(bytes > 0);
        let file = std::fs::File::open(&zip_path).unwrap();
        let mut archive = zip::ZipArchive::new(file).unwrap();
        assert_eq!(archive.len(), 2);
        let mut names: Vec<String> = (0..archive.len())
            // zip 9: `name` is fallible (non-UTF8 entries); ours are ASCII paths.
            .map(|i| archive.by_index(i).unwrap().name().unwrap().into_owned())
            .collect();
        names.sort();
        assert_eq!(names, vec!["manifest.json", "text/ch001.json"]);
        std::fs::remove_dir_all(&root).ok();
    }

    #[test]
    fn sha256_matches_known_vector() {
        let root = std::env::temp_dir().join(format!(
            "auloud-send-hash-{}",
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|e| e.as_nanos())
                .unwrap_or(0)
        ));
        std::fs::create_dir_all(&root).unwrap();
        let file = root.join("abc.txt");
        std::fs::write(&file, "abc").unwrap();
        assert_eq!(
            sha256_file(&file).unwrap(),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        std::fs::remove_dir_all(&root).ok();
    }

    #[test]
    fn replies_map_to_outcomes() {
        for (body, status) in [
            (
                r#"{"ok":true,"bookId":"b","title":"T"}"#,
                ReceiveStatus::Received,
            ),
            (
                r#"{"ok":true,"bookId":"b","title":"T","updated":true}"#,
                ReceiveStatus::Updated,
            ),
            (
                r#"{"ok":true,"bookId":"b","title":"T","duplicate":true}"#,
                ReceiveStatus::AlreadyInstalled,
            ),
        ] {
            assert_eq!(
                parse_send_response(200, body),
                SendOutcome::Sent {
                    book_id: "b".to_owned(),
                    title: "T".to_owned(),
                    status,
                }
            );
        }
        assert_eq!(
            parse_send_response(200, r#"{"ok":false,"error":"x: y: z"}"#),
            SendOutcome::Failed("x: y: z".to_owned())
        );
        for (status, recovery) in [(413, "USB"), (429, "reopen Receive"), (507, "Free space")] {
            let SendOutcome::Failed(message) = parse_send_response(status, "private") else {
                panic!("expected a refused transfer")
            };
            assert!(message.contains(recovery));
            assert!(!message.contains("private"));
        }
        assert_eq!(
            parse_send_response(403, "{}"),
            SendOutcome::Failed("wrong pairing code (check the tablet screen)".to_owned())
        );
        assert_eq!(
            parse_send_response(409, "{}"),
            SendOutcome::Failed("hash mismatch in transit (resend the bundle)".to_owned())
        );
        assert_eq!(
            parse_send_response(400, r#"{"ok":false,"error":"m: r: d"}"#),
            SendOutcome::Failed("m: r: d".to_owned())
        );
        assert!(matches!(
            parse_send_response(500, "boom"),
            SendOutcome::Failed(_)
        ));
    }

    #[test]
    fn byte_sizes_read_honestly() {
        assert_eq!(human_bytes(0), "0 B");
        assert_eq!(human_bytes(999), "999 B");
        assert_eq!(human_bytes(128 * 1024 * 1024), "128.0 MB");
    }

    #[test]
    fn tablet_reply_cannot_echo_the_pairing_code_in_the_result() {
        let outcome = parse_send_response(
            200,
            r#"{"ok":true,"bookId":"123456","title":"Title 123456"}"#,
        );
        assert_eq!(
            redact_code(outcome, "123456"),
            SendOutcome::Sent {
                book_id: "[redacted]".to_owned(),
                title: "Title [redacted]".to_owned(),
                status: ReceiveStatus::Received,
            }
        );
        assert_eq!(
            redact_code(SendOutcome::Failed("bad code 123456".to_owned()), "123456"),
            SendOutcome::Failed("bad code [redacted]".to_owned())
        );
    }

    #[test]
    fn tablet_upload_has_exact_framing_and_can_stop_mid_body() {
        use std::io::{BufRead, BufReader};
        use std::net::TcpListener;
        let path = std::env::temp_dir().join(format!("wire-{}.zip", std::process::id()));
        let payload = vec![0xab; 512 * 1024];
        std::fs::write(&path, &payload).unwrap();
        let hash = sha256_file(&path).unwrap();
        for stop in [false, true] {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let url = format!("http://{}/bundle", listener.local_addr().unwrap());
            let server = std::thread::spawn(move || {
                let mut socket = BufReader::new(listener.accept().unwrap().0);
                socket
                    .get_ref()
                    .set_read_timeout(Some(std::time::Duration::from_secs(5)))
                    .unwrap();
                let mut headers = String::new();
                while !headers.ends_with("\r\n\r\n") {
                    assert!(socket.read_line(&mut headers).unwrap() > 0);
                }
                let headers = headers.to_ascii_lowercase();
                assert!(!headers.contains("transfer-encoding"));
                let len = headers
                    .lines()
                    .find_map(|l| l.strip_prefix("content-length: "))
                    .unwrap()
                    .parse::<usize>()
                    .unwrap();
                let mut body = vec![0; len];
                let result = socket.read_exact(&mut body);
                if stop {
                    assert!(result.is_err());
                } else {
                    result.unwrap();
                    socket
                        .get_mut()
                        .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 11\r\n\r\n{\"ok\":true}")
                        .unwrap();
                }
                (headers, body)
            });
            let cancel = AtomicBool::new(false);
            let phases = std::cell::RefCell::new(Vec::new());
            let outcome = push_zip(
                &url,
                "123456",
                &hash,
                &path,
                payload.len() as u64,
                &cancel,
                &|phase| {
                    if stop && phase.contains(" of ") {
                        cancel.store(true, Ordering::Relaxed);
                    }
                    phases.borrow_mut().push(phase);
                },
            );
            let (headers, body) = server.join().unwrap();
            if stop {
                assert!(matches!(outcome, SendOutcome::Failed(_)));
                continue;
            }
            assert!(matches!(outcome, SendOutcome::Sent { .. }));
            let boundary = headers
                .lines()
                .find_map(|l| l.strip_prefix("content-type: multipart/form-data; boundary="))
                .unwrap();
            let prefix = format!("--{boundary}\r\nContent-Disposition: form-data; name=\"bundle\"; filename=\"bundle.zip\"\r\nContent-Type: application/zip\r\n\r\n");
            let suffix = format!("\r\n--{boundary}--\r\n");
            assert!(
                body.strip_prefix(prefix.as_bytes())
                    .unwrap()
                    .strip_suffix(suffix.as_bytes())
                    .unwrap()
                    == payload
            );
            assert_eq!(
                phases.borrow().last().unwrap(),
                "Waiting for tablet confirmation"
            );
        }
        std::fs::remove_file(path).unwrap();
    }

    #[test]
    fn tablet_agent_disables_proxies_and_redirects() {
        let agent = make_http_agent(true);
        assert!(agent.config().proxy().is_none());
        assert_eq!(agent.config().max_redirects(), 0);
    }

    #[test]
    fn tablet_redirect_is_returned_without_contacting_the_target() {
        use std::io::{BufRead, BufReader};
        use std::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/bundle", listener.local_addr().unwrap());
        let target = TcpListener::bind("127.0.0.1:0").unwrap();
        let location = target.local_addr().unwrap();
        let server = std::thread::spawn(move || {
            let mut socket = BufReader::new(listener.accept().unwrap().0);
            let mut headers = String::new();
            while !headers.ends_with("\r\n\r\n") {
                assert!(socket.read_line(&mut headers).unwrap() > 0);
            }
            write!(socket.get_mut(), "HTTP/1.1 307 Temporary Redirect\r\nLocation: http://{location}/other\r\nContent-Length: 0\r\n\r\n").unwrap();
        });
        let response = make_http_agent(true)
            .post(url)
            .header("X-Pairing-Code", "012345")
            .config()
            .timeout_global(Some(std::time::Duration::from_secs(3)))
            .build()
            .send_empty()
            .unwrap();
        server.join().unwrap();
        assert_eq!(response.status(), 307);
        target.set_nonblocking(true).unwrap();
        assert_eq!(
            target.accept().unwrap_err().kind(),
            std::io::ErrorKind::WouldBlock
        );
    }
}
