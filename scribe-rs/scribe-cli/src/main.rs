// SPDX-License-Identifier: AGPL-3.0-or-later
//! `scribe-rs` command line front end (binary name stays `scribe-rs` until v3.0).
//!
//! RS5 wires `validate` and the `doctor` skeleton; until then both commands
//! say so and exit 2 (reserved for "not built yet", never a bundle verdict).

use clap::{Parser, Subcommand};
use scribe_host::send::{send_bundle, ReceiveStatus, SendOutcome, DEFAULT_PORT};
use serde_json::json;
use std::{
    io::{self, IsTerminal, Read},
    net::{Ipv4Addr, SocketAddrV4},
    path::{Path, PathBuf},
    process::ExitCode,
};

#[derive(Parser)]
#[command(name = "scribe-rs", about = "Auloud Scribe (Rust port, parity build)")]
struct Cli {
    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    /// Send a bundle to a tablet over Wi-Fi.
    Send {
        #[arg(long, value_name = "DIR")]
        bundle: PathBuf,
        #[arg(long, value_name = "IP[:port]")]
        address: String,
        /// Read the six-digit pairing code from standard input.
        #[arg(long, required = true)]
        pairing_code_stdin: bool,
        #[arg(long, default_value_t=DEFAULT_PORT, value_parser=clap::value_parser!(u16).range(1..))]
        port: u16,
        #[arg(long)]
        json: bool,
    },
    /// Run the spec checks over a bundle (RS5).
    Validate {
        /// Bundle directory to validate.
        bundle: String,
        /// Emit the normalized JSON form for the parity harness.
        #[arg(long)]
        json: bool,
    },
    /// Check ffmpeg/ffprobe, workspace and toolchain (RS5 skeleton).
    Doctor {
        /// Emit the normalized JSON form for the parity harness.
        #[arg(long)]
        json: bool,
    },
}

fn send(bundle: &Path, address: &str, port: u16) -> Result<ReceiveStatus, &'static str> {
    let target = match address.parse::<Ipv4Addr>() {
        Ok(ip) => SocketAddrV4::new(ip, port),
        Err(_) => address
            .parse::<SocketAddrV4>()
            .map_err(|_| "Invalid tablet address")?,
    };
    if target.port() == 0 {
        return Err("Invalid tablet address");
    }
    const INVALID_CODE: &str = "Expected six ASCII digits on stdin";
    let mut input = String::new();
    let stdin = io::stdin();
    if stdin.is_terminal() {
        stdin.read_line(&mut input)
    } else {
        stdin.take(9).read_to_string(&mut input)
    }
    .map_err(|_| INVALID_CODE)?;
    let code = input
        .strip_suffix("\r\n")
        .or_else(|| input.strip_suffix('\n'))
        .unwrap_or(&input);
    if code.len() != 6 || !code.bytes().all(|b| b.is_ascii_digit()) {
        return Err(INVALID_CODE);
    }
    let manifest: serde_json::Value = std::fs::File::open(bundle.join("manifest.json"))
        .ok()
        .and_then(|file| serde_json::from_reader(file).ok())
        .ok_or("Cannot read bundle manifest")?;
    let expected = manifest["id"]
        .as_str()
        .filter(|id| !id.is_empty())
        .ok_or("Missing bundle ID")?;
    match send_bundle(
        bundle,
        &target.ip().to_string(),
        target.port(),
        code,
        |_| {},
    ) {
        SendOutcome::Sent {
            book_id, status, ..
        } if book_id == expected => Ok(status),
        SendOutcome::Sent { .. } => Err("Tablet reported a different audiobook"),
        SendOutcome::Failed(_) => Err("Bundle transfer failed"),
    }
}

fn main() -> ExitCode {
    let (json, result) = match Cli::try_parse().map(|cli| cli.command) {
        Ok(Command::Send {
            bundle,
            address,
            port,
            json,
            ..
        }) => (json, send(&bundle, &address, port)),
        Ok(_) => {
            eprintln!("scribe-rs: this command arrives in RS5");
            return ExitCode::from(2);
        }
        Err(err) if err.use_stderr() && std::env::args_os().any(|arg| arg == "send") => {
            // Clap diagnostics can include rejected arguments, including a pasted code.
            (
                std::env::args_os().any(|arg| arg == "--json"),
                Err("Invalid send arguments"),
            )
        }
        Err(err) => err.exit(),
    };
    match result {
        Ok(status) => {
            if json {
                println!("{}", json!({"ok":true,"status":status}));
            } else {
                println!("{}", status.message("Bundle"));
            }
            ExitCode::SUCCESS
        }
        Err(error) => {
            if json {
                println!("{}", json!({"ok":false,"error":error}));
            } else {
                eprintln!("{error}");
            }
            ExitCode::FAILURE
        }
    }
}
