// SPDX-License-Identifier: AGPL-3.0-or-later
//! Run with FFmpeg and ffprobe on PATH:
//! cargo run -p scribe-spec --example compare_mp3
//! The native duration includes encoder delay and padding. ffprobe versions
//! may trim them. VBR stream bitrate can include metadata overhead.

use scribe_spec::mp3::inspect;
use std::{env, fs, path::Path, process::Command};

fn compare(path: &Path, expected_cbr: Option<bool>) {
    let native = inspect(&fs::read(path).unwrap());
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
        .output()
        .unwrap();
    let report = String::from_utf8(probe.stdout).unwrap();
    let sizes: Vec<u32> = report
        .lines()
        .filter_map(|line| line.strip_prefix("size="))
        .map(|v| v.parse().unwrap())
        .collect();
    let fields: Vec<_> = report
        .lines()
        .filter(|line| !line.starts_with("size="))
        .collect();
    let cbr = sizes
        .iter()
        .max()
        .zip(sizes.iter().min())
        .map(|(max, min)| max - min <= 1);
    println!(
        "{} native={native:?} ffprobe success={} {fields:?} packets={} cbr={cbr:?}",
        path.file_name().unwrap().to_string_lossy(),
        probe.status.success(),
        sizes.len()
    );
    assert_eq!(native.as_ref().map(|n| n.cbr_frames), expected_cbr);
    if let Some(n) = native {
        assert!(probe.status.success());
        assert!(fields.contains(&"codec_name=mp3"));
        assert!(fields.contains(&format!("sample_rate={}", n.sample_rate).as_str()));
        assert!(fields.contains(&format!("channels={}", n.channels).as_str()));
        assert_eq!(sizes.len() as u64, n.frames);
        assert_eq!(cbr, expected_cbr);
        if n.cbr_frames {
            assert!(fields.contains(&format!("bit_rate={}", n.bit_rate_bps).as_str()));
        }
        let seconds: f64 = fields
            .iter()
            .find_map(|line| line.strip_prefix("duration="))
            .unwrap()
            .parse()
            .unwrap();
        println!(
            "encoded minus probed duration = {:.1} ms",
            n.duration_ms as f64 - seconds * 1000.
        );
    } else if path.extension().unwrap() == "m4a" {
        assert!(probe.status.success() && fields.contains(&"codec_name=aac"));
    }
}

fn main() -> std::io::Result<()> {
    let dir = env::temp_dir().join(format!("scribe-mp3-{}", std::process::id()));
    fs::create_dir(&dir)?;
    for (name, options, cbr) in [
        ("cbr.mp3", ["libmp3lame", "-b:a", "64k"], Some(true)),
        ("vbr.mp3", ["libmp3lame", "-q:a", "4"], Some(false)),
        ("aac.m4a", ["aac", "-b:a", "64k"], None),
    ] {
        let path = dir.join(name);
        assert!(Command::new("ffmpeg")
            .args([
                "-v",
                "error",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:sample_rate=24000:duration=2",
                "-c:a"
            ])
            .args(options)
            .arg(&path)
            .status()?
            .success());
        compare(&path, cbr);
        if name == "cbr.mp3" {
            let bytes = fs::read(&path)?;
            for (file, input) in [
                ("truncated.mp3", &bytes[..bytes.len() - 17]),
                ("malformed.mp3", b"invalid audio".as_slice()),
            ] {
                let bad = dir.join(file);
                fs::write(&bad, input)?;
                compare(&bad, None);
                fs::remove_file(bad)?;
            }
        }
        fs::remove_file(path)?;
    }
    fs::remove_dir(dir)
}
