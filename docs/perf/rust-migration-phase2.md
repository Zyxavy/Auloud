# Phase 2 · Scribe chapter memory

[Issue 62](https://github.com/Zyxavy/Auloud/issues/62) set a 60% reduction target for peak assembly memory. The median fell **87.6%** for a cached 20-minute chapter. The change combines two-pass streaming with Rust peak detection and PCM conversion. These runs do not isolate Rust's contribution.

Compared Phase 1 `acbe1df` with `ab97356` on Windows, Core i5-13500HX, 20 logical processors, 24 GB RAM. Each benchmark alternated the order of five pairs. Cells show median (minimum to maximum). The tables use runs collected after builds and tests finished.

## Cached assembly

The [assembly benchmark](../../scribe/dev/bench_assembly.py) runs each implementation in a fresh process. It replays two cached 24 kHz mono tones across 300 sentences and measures FLAC decoding through PCM16 hashing. Peak working set includes the interpreter. The retained in-memory reference runs the original gain and conversion sequence. The candidate requires the release Rust library.

| Metric | In memory | Streaming |
| --- | ---: | ---: |
| Peak MiB | 362.18 (362.04 to 362.66) | 44.87 (44.54 to 44.98) |
| Seconds | 1.61 (1.58 to 1.70) | 1.63 (1.55 to 1.67) |

All ten runs matched on PCM16 and timing hashes, gains, 28,800,000 samples and 1,200,000 ms. See [raw assembly results](phase2-assembly.json).

## Concurrent exports

The [export benchmark](../../scribe/dev/bench_stream_export.py) uses the packaged Windows CPU helper and its FFmpeg. For the baseline it loads the Phase 1 build, assembly and encoding modules from Git. Two workers export a short and long chapter with 207 sentences including headings. Each sentence uses a deterministic three-second tone on an exact PCM grid. Each fresh process starts with an empty speech cache, then forces both chapters to render again from the populated cache.

First chapter time ends at the first validated chapter. Total time includes independent bundle validation. The sampler sums working sets of Python, FFmpeg and ffprobe under the isolated helper directory with a 300 ms sleep between samples. It can miss short peaks. The assembly target applies to the isolated benchmark above.

| Cache and metric | Phase 1 | Streaming |
| --- | ---: | ---: |
| Cold peak MiB | 124.26 (123.37 to 127.64) | 74.36 (73.26 to 75.20) |
| Cold first chapter, s | 2.79 (2.08 to 2.96) | 2.92 (2.91 to 3.08) |
| Cold total, s | 16.15 (14.59 to 16.74) | 16.59 (16.26 to 16.76) |
| Warm peak MiB | 142.21 (136.41 to 179.70) | 77.88 (77.04 to 79.07) |
| Warm first chapter, s | 1.91 (0.80 to 2.01) | 1.87 (1.79 to 1.93) |
| Warm total, s | 11.61 (6.63 to 11.70) | 11.57 (11.31 to 12.12) |

All 20 exports validated, with identical MP3 and timed-text hashes across both chapters. Cold runs had 183 misses and 24 hits. Warm runs had 207 hits. Median sampled memory fell 40% cold and 45% warm. Cold exports took 0.44 seconds longer at the median. Timing ranges overlap, so these data support a memory improvement without establishing a latency improvement. The initial warm first-chapter slowdown seen during parallel builds did not recur. See [raw export results](phase2-exports.json).

## Why keep a temporary file?

A three-second float32 sine wave at 24 kHz changed 61,503 of 72,000 samples after a 24-bit FLAC round trip. Re-reading the cache on the second pass could therefore change a cold export. The spool holds only speech, at 96,000 bytes per second. Memory still includes the largest input sentence, per-sentence metadata and conversion buffers of up to 48,000 samples.

Prototype timings in milliseconds for 100 repetitions of the same sentence per trial follow. FLAC replay reads a cached file. Spooling includes writing the decoded samples and reading them back. Speech inspection runs separately on decoded audio and stays in Python.

| Operation | Six trials (ms) |
| --- | --- |
| FLAC replay | 310.7, 283.1, 264.4, 269.5, 275.0, 275.4 |
| Float32 spool | 45.9, 53.4, 51.9, 33.4, 44.0, 46.0 |
| Speech inspection | 382.3, 403.3, 388.4, 394.4, 345.4, 336.8 |

## Reproduce from the repository root

```powershell
cargo build --manifest-path scribe-rs/Cargo.toml --locked --release -p scribe-core
uv run --directory scribe --locked --extra ui python dev/bench_assembly.py
uv run --directory scribe --locked --extra ui python dev/package_helper.py --out ../logs/phase2-release/helper --variant cpu
scribe/.venv/Scripts/python.exe scribe/dev/bench_stream_export.py logs/phase2-release/helper
```

## Verification on 17 December 2026

- `./scripts/verify.ps1 scribe` passed lint, wheel build and 1,422 tests. The Lessac low Piper model was absent and Windows denied symlink creation, so two tests skipped. Five warnings came from Starlette and Windows handle cleanup in lock tests.
- `uv run --locked --extra ui pytest -q tests/test_native_audio.py tests/test_stream_assembly.py tests/test_stream_recovery.py` passed 18 tests from `scribe/`. This includes two recovery cases added after the full suite started. Both use real FFmpeg and verify cleanup and resume without new synthesis.
- Ruff check and format check passed for all 12 changed Python files. `git diff --check acbe1df` passed.
- In `scribe-rs/`, `cargo fmt --all -- --check`, `cargo clippy --workspace --all-targets --locked -- -D warnings` and `cargo test --workspace --locked` passed with 169 Rust tests. The initial `cargo deny check` flagged RUSTSEC-2026-0649, RUSTSEC-2026-0650 and RUSTSEC-2026-0659. After updating only serde_json from 1.0.152 to 1.0.157, all four checks passed.
- `./scripts/verify.ps1 desktop` passed type checking, 65 frontend tests, both builds, 67 app and host tests and 89 Playwright tests. The app and host tests overlap the workspace suite.
- Built the Windows CPU helper, then restaged its release binaries and regenerated its manifest after the patch. Built the release app with `npm.cmd run tauri build -- --no-bundle` in `scribe-rs/scribe-app/`. With the executable beside the helper, `scribe/dev/bench_range.py --devices cpu --sizes 1 --runs 1` validated a cold and warm Kokoro export of chapter 201. See the [desktop setup](desktop-ranges.md) for model and workspace arguments.
