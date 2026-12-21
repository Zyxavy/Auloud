# P13 Scribe validation and speech inspection

[#79](https://github.com/Zyxavy/Auloud/issues/79) uses `9f7ce19` as its base.
Scribe reuses FFprobe measurements within a build and can inspect speech with
Rust. FFprobe remains authoritative for audio validation under
[D-255](../DECISIONS.md#d-255-generate-shared-validation-tables-from-scribe-spec).
P13 leaves Kokoro CUDA precision unchanged.

## Reuse ends with the build

Each selected chapter owns one `ChapterProbe`. Encode or resume measures the
audio with FFprobe and checks its SHA-256 before and after inspection. Resume
first compares the current digest with the chapter record. A saved digest
alone cannot supply a measurement.

The build retains a result only when it has a duration and constant-size
frames within tolerance. Staging hashes the copied audio again. A missing
measurement or a different digest fails validation. The validator still checks
the bundle against the [spec](../03-BundleSpec.md). An explicit
`uv run scribe validate <bundle-dir>` probes rendered audio afresh.

## Export and explicit validation

The [validation benchmark](scribe-p13-validation.jsonl) discarded one warmup
pair per size, then alternated run order over five pairs. Cold builds used an
empty render workspace. Warm builds reused that workspace with a new output
directory. Each side used one worker and disabled the native audio library
to isolate probe reuse. Times exclude interpreter startup, imports, fixture
creation, and output comparisons.

| Chapters | Operation | FFprobe calls, base / P13 | Base median seconds (range) | P13 median seconds (range) |
| ---: | --- | ---: | ---: | ---: |
| 1 | Cold export | 3 / 1 | 1.602 (1.448 to 1.842) | 1.353 (1.292 to 1.937) |
| 1 | Warm export | 2 / 1 | 0.455 (0.399 to 0.505) | 0.332 (0.283 to 0.539) |
| 1 | Validate MP3 | 1 / 1 | 0.181 (0.168 to 0.249) | 0.175 (0.162 to 0.286) |
| 1 | Validate M4A | 1 / 1 | 0.206 (0.160 to 0.315) | 0.174 (0.163 to 0.232) |
| 50 | Cold export | 150 / 50 | 28.154 (26.386 to 30.832) | 19.082 (18.457 to 19.295) |
| 50 | Warm export | 100 / 50 | 18.272 (17.044 to 20.158) | 10.257 (9.968 to 10.564) |
| 50 | Validate MP3 | 50 / 50 | 8.872 (8.635 to 9.732) | 8.673 (8.522 to 8.895) |
| 50 | Validate M4A | 50 / 50 | 8.934 (8.723 to 9.763) | 8.597 (8.517 to 8.676) |

Cold exports now probe only at encode. Warm exports probe only at resume.
Both 50-chapter exports took less time in every pair. The single-chapter
ranges overlap. Summed FFprobe subprocess times can overlap other export
work, so subtracting them would overstate the wall time saved.

Explicit validation still starts FFprobe once per rendered chapter. For 50
chapters the median summed probe time was 7.890 s for MP3 and 7.818 s for
M4A. Both formats spend most of validation in FFprobe. Scribe exports MP3.
The benchmark transcoded one shared M4A input per size with FFmpeg. It gives
no evidence of an M4A-specific cost or how often users validate device
bundles. Defer a separate M4A parser until that workload justifies maintaining
and checking another implementation.

Every cold build rendered 11 synthetic sentences per chapter. Warm builds
skipped every chapter and made zero synthesis calls. Timed text and audio
SHA-256 fingerprints, chapter counts, and total durations matched across
exports and revisions. Both formats passed explicit validation. No probe
failed and no sentence was omitted. The deterministic noise engine triggered
10 speech review warnings per chapter and zero failures. These short clips
measure export overhead and say nothing about voice quality or model speed.

## Speech inspection

[Five paired rounds](scribe-p13-speech.json) timed `inspect_speech` after
warmup, alternating which implementation ran first. Each round used 68
synthetic inputs eight times per implementation, or 544 calls and 28,464,000
mono samples at 24 kHz. The benchmark checked every ordered reason list
against NumPy and exercised all six codes. Native warmup disabled the NumPy
frame calculation to detect unexpected fallback.

| Elapsed time per batch | Median (ms) | Range (ms) |
| --- | ---: | ---: |
| NumPy fallback | 893.9 | 871.5 to 915.5 |
| Release Rust DLL | 214.2 | 107.1 to 281.6 |
| NumPy minus Rust within each pair | 675.6 | 633.9 to 786.8 |

Python computes text metrics and maps the Rust bit mask to the canonical
reason order. It uses NumPy when the native function is unavailable or
returns an unusable mask. These timings exclude synthesis, encoding, and
bundle validation. The run did not profile the CPU or isolate the cause of
the Rust timing spread. It supports no estimate of total book build time.

## Why MP3 inspection stays experimental

The [comparison log](scribe-p13-mp3.jsonl) covers 64 repository MP3 fixtures.
The inspector declined 58 empty files. The six nonempty files and four new
libmp3lame encodes (three CBR and one VBR) matched FFprobe to 0 ms after
accounting for encoder delay and padding. All ten passed the 50 ms tolerance,
sample rate, channel count, packet count, CBR classification, and applicable
CBR bitrate checks. The duration fields measure audio length.

The inspector declined all ten truncations and ten malformed replacements,
plus nine missing frames and nine broken sync headers. It still returned
measurements for nine overwritten final-frame payloads and one final-byte
flip. These **ten silent acceptances** count known mutations even when
FFprobe succeeds. FFprobe also exited successfully without diagnostics on
all ten. Neither metadata check proves that every frame decodes correctly.
The promotion rule requires the inspector to decline damaged input so the
caller can fall back. The summary records `promotion_ready: false`.

The MP3 inspector declined all four M4A controls, including clean AAC,
truncation, invalid data, and a damaged box header. FFprobe identified the
clean AAC stream. These controls check format separation only.

## Reproduction

Run in PowerShell at the repository root with FFmpeg (including libmp3lame)
and FFprobe on PATH. The validation benchmark archives `9f7ce19` from local
Git history and requires a new output filename. Read the last JSON line of
`compare_mp3` for the promotion decision.

```powershell
Push-Location scribe-rs
cargo run --release -p scribe-spec --example compare_mp3
cargo build --release -p scribe-core --target-dir ../logs/p13/native
Pop-Location
$env:SCRIBE_AUDIO_LIBRARY = (Resolve-Path logs/p13/native/release/scribe_core.dll).Path
Push-Location scribe
uv run python dev/bench_p13_validation.py --out ../logs/p13/validation-rerun.jsonl
uv run python -m dev.bench_p13_speech
Pop-Location
```

## Verification

On 2026-12-21, Scribe built a wheel in a clean environment with locked
dependencies. With the release DLL, 1,534 tests passed and 3 skipped.
Two skips required Windows symlink privileges. The third required the
missing `en_US-lessac-low` voice. The suite reported 8 warnings.
Ruff lint and format checks passed across Scribe.

The Rust workspace passed formatting, Clippy with `-D warnings`, tests,
and `cargo deny check`. The desktop Svelte check was clean. All 66 Node
tests, 67 desktop Rust tests, and 91 Chromium tests passed.
