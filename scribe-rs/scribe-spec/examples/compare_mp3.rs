// SPDX-License-Identifier: AGPL-3.0-or-later
//! cargo run --locked -p scribe-spec --example compare_mp3
//! stdout is JSONL. A completed experiment may report promotion_ready=false.

use scribe_spec::mp3::inspect;
use std::{
    env, fs, io,
    path::{Path, PathBuf},
    process::Command,
};

#[derive(Default)]
struct Gate {
    clean: usize,
    mismatches: usize,
    silent: usize,
    controls_failed: usize,
}

fn json(value: Option<impl ToString>) -> String {
    value.map_or_else(|| "null".into(), |v| v.to_string())
}

fn compare(path: &Path, id: &str, case: &str, gate: &mut Gate) -> io::Result<()> {
    let native = inspect(&fs::read(path)?);
    let probe = Command::new("ffprobe")
        .args([
            "-v",
            "error",
            "-select_streams",
            "a:0",
            "-show_entries",
            "stream=codec_name,channels,sample_rate,bit_rate:format=duration:packet=size",
            "-of",
            "default=noprint_wrappers=1",
        ])
        .arg(path)
        .output()?;
    let report = String::from_utf8_lossy(&probe.stdout);
    let field = |key: &str| report.lines().find_map(|line| line.strip_prefix(key));
    let sizes: Vec<u32> = report
        .lines()
        .filter_map(|line| line.strip_prefix("size=")?.parse().ok())
        .collect();
    let cbr = sizes
        .iter()
        .max()
        .zip(sizes.iter().min())
        .map(|(max, min)| max - min <= 1);
    let duration = field("duration=")
        .and_then(|s| s.parse::<f64>().ok())
        .filter(|s| s.is_finite())
        .map(|s| (s * 1000.).round() as u64);
    let bitrate = field("bit_rate=").and_then(|s| s.parse::<u64>().ok());
    let n = native.as_ref();
    let delta = n.zip(duration).map(|(n, ms)| n.duration_ms.abs_diff(ms));
    let success = probe.status.success();
    let m4a = path.extension().is_some_and(|ext| ext == "m4a");
    let verdict = if m4a {
        if n.is_some() || (case == "clean" && !(success && field("codec_name=") == Some("aac"))) {
            gate.controls_failed += 1;
            "control_failed"
        } else {
            "unsupported_m4a"
        }
    } else if case != "clean" {
        if n.is_some() {
            gate.silent += 1;
            "silent_corrupt_acceptance"
        } else {
            "fallback"
        }
    } else {
        gate.clean += 1;
        let matches = n.is_some_and(|n| {
            success
                && probe.stderr.is_empty()
                && field("codec_name=") == Some("mp3")
                && field("sample_rate=").and_then(|s| s.parse().ok()) == Some(n.sample_rate)
                && field("channels=").and_then(|s| s.parse().ok()) == Some(n.channels)
                && sizes.len() as u64 == n.frames
                && cbr == Some(n.cbr_frames)
                && (!n.cbr_frames || bitrate == Some(n.bit_rate_bps))
                && n.trim.is_some()
                && delta.is_some_and(|ms| ms <= 50)
        });
        if matches {
            "agree"
        } else {
            gate.mismatches += 1;
            if n.is_none() {
                "unsupported_mp3"
            } else {
                "mismatch"
            }
        }
    };
    println!(
        r#"{{"id":"{id}","case":"{case}","verdict":"{verdict}","ffprobe_success":{success},"ffprobe_error":{},"ffprobe_ms":{},"encoded_ms":{},"native_ms":{},"abs_delta_ms":{},"ffprobe_bps":{},"native_bps":{},"ffprobe_cbr":{},"native_cbr":{},"packets":{},"frames":{}}}"#,
        !probe.stderr.is_empty(),
        json(duration),
        json(n.map(|n| n.encoded_duration_ms)),
        json(n.map(|n| n.duration_ms)),
        json(delta),
        json(bitrate),
        json(n.map(|n| n.bit_rate_bps)),
        json(cbr),
        json(n.map(|n| n.cbr_frames)),
        sizes.len(),
        json(n.map(|n| n.frames))
    );
    Ok(())
}

fn exercise(path: &Path, id: &str, dir: &Path, gate: &mut Gate) -> io::Result<()> {
    let mut bytes = fs::read(path)?;
    if bytes.is_empty() {
        return compare(path, id, "empty", gate);
    }
    compare(path, id, "clean", gate)?;
    let bad = dir.join("bad").with_extension(path.extension().unwrap());
    let mut damage = |case, data: &[u8]| {
        fs::write(&bad, data)?;
        compare(&bad, id, case, gate)
    };
    let len = bytes.len();
    damage("truncated", &bytes[..len.saturating_sub(17)])?;
    damage("malformed", b"invalid audio")?;
    if bad.extension().unwrap() == "m4a" {
        bytes[..8].fill(0xff);
        damage("broken_box", &bytes)?;
    } else if len > 192 && bytes[len - 192..].starts_with(&[0xff, 0xf3, 0x84]) {
        // Scribe's 24 kHz mono 64 kbps streams have 192-byte frames.
        damage("missing_frame", &bytes[..len - 192])?;
        bytes[len - 192] = 0;
        damage("broken_sync", &bytes)?;
        bytes[len - 192] = 0xff;
        bytes[len - 188..].fill(0xff);
        damage("broken_payload", &bytes)?;
    } else {
        bytes[len - 1] ^= 0xff;
        damage("payload_flip", &bytes)?;
    }
    fs::remove_file(bad)
}

fn fixtures(dir: &Path, paths: &mut Vec<PathBuf>) -> io::Result<()> {
    for entry in fs::read_dir(dir)? {
        let path = entry?.path();
        if path.is_dir() {
            fixtures(&path, paths)?;
        } else if path
            .extension()
            .is_some_and(|ext| ext.eq_ignore_ascii_case("mp3"))
        {
            paths.push(path);
        }
    }
    Ok(())
}

fn main() -> io::Result<()> {
    let dir = env::temp_dir().join(format!("scribe-mp3-{}", std::process::id()));
    fs::create_dir(&dir)?;
    let mut gate = Gate::default();
    let mut paths = Vec::new();
    fixtures(
        &Path::new(env!("CARGO_MANIFEST_DIR")).join("../../spec/fixtures"),
        &mut paths,
    )?;
    paths.sort();
    for (index, path) in paths.iter().enumerate() {
        exercise(path, &format!("fixture-{index}"), &dir, &mut gate)?;
    }
    for (id, options, ms) in [
        ("cbr", ["libmp3lame", "-b:a", "64k"], 101),
        ("cbr", ["libmp3lame", "-b:a", "64k"], 2000),
        ("cbr", ["libmp3lame", "-b:a", "64k"], 12347),
        ("vbr", ["libmp3lame", "-q:a", "4"], 2000),
        ("aac", ["aac", "-b:a", "64k"], 2000),
    ] {
        let path = dir.join(if id == "aac" { "tone.m4a" } else { "tone.mp3" });
        assert!(Command::new("ffmpeg")
            .args(["-v", "error", "-f", "lavfi", "-i"])
            .arg(format!(
                "sine=frequency=440:sample_rate=24000:duration={ms}ms"
            ))
            .arg("-c:a")
            .args(options)
            .arg(&path)
            .status()?
            .success());
        exercise(&path, &format!("{id}-{ms}"), &dir, &mut gate)?;
        fs::remove_file(path)?;
    }
    fs::remove_dir(dir)?;
    let Gate {
        clean,
        mismatches,
        silent,
        controls_failed,
    } = gate;
    println!(
        r#"{{"fixtures":{},"clean_mp3":{clean},"mismatches":{mismatches},"silent_corrupt_acceptances":{silent},"controls_failed":{controls_failed},"promotion_ready":{}}}"#,
        paths.len(),
        !paths.is_empty() && mismatches == 0 && silent == 0 && controls_failed == 0
    );
    Ok(())
}
