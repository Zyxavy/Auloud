# DE4: smoke run of the auto engine default

Date: 2026-11-29. Branch feat/default-rust-engine. Follows D-218 (`--engine auto` is the default, DE3). Measurement only; no code changed.

## Setup
- Hardware: NVIDIA GeForce RTX 4050 Laptop GPU, 6141 MiB. nvidia-smi before the run: 5921 MiB free, 0% utilization.
- Book: Reverend Insanity, source `D:/Downloads/Reverend_Insanity.epub` (sha256 004004d2..., same file as RP3). Book id d87f326b-4bc2-55e3-9899-c7d0d16424cc.
- Orchestrator: `cargo build --release -p scribe-orchestrator` was run first (already up to date).
- `SCRIBE_ORCHESTRATOR` was unset for every run. The CLI printed `using Rust orchestrator: D:\Projects\Auloud\scribe-rs\target\release\scribe-orchestrator.exe`.
- Work roots: two empty temp roots, each holding only copies of `script.json` and `cast.yaml` from the owner work dir (`scribe/.scribe/d87f326b-...`). The owner work dir, its cache and the bundles were not written. The temp roots were deleted after the runs.
- Commands were run from `scribe/` as `uv run --no-sync python cli.py build`.

## Run 1: default flags, chapters 221-222
Command: `build <epub> --work-dir <tmp> --out-dir <tmp>/out --chapters 221-222 --events-jsonl <tmp>/events.jsonl` (no engine flags).

| Check | Result |
|---|---|
| engine line | `engine: rust 2 workers x 4 threads (5.8 GB free VRAM)` |
| exit code | 0 |
| summary | rendered 2, skipped 0, failed 0 |
| sentence audio | 4 cached, 299 rendered |
| total audio | 26:31 (1591494 ms) |
| wall time / RTF | 84.5 s / 18.84x |
| events.jsonl | 316 records: 303 sentence, 10 synth_progress, 2 chapter_done, 1 build_done. 0 all-null records. Last synth_progress: done 303 of 303 |
| `scribe validate` | valid |

## Run 2: pause check, chapters 223-224
A fresh temp root. The build was started with `--stop-file`, and the stop file was created about 20 s after the start. The orchestrator workers were already ready by then.

| Check | Result |
|---|---|
| stop to exit | 0.8 s (exit code 1, message `build failed: build: stopped: rust orchestrator terminated (sentence cache kept)`) |
| bundle | none written |
| cache | 61 cache files kept |

Rerun: the same command with no stop file and the same out dir.

| Check | Result |
|---|---|
| engine line | `engine: rust 2 workers x 4 threads (5.8 GB free VRAM)` |
| exit code | 0 |
| sentence audio | 64 cached, 252 rendered (316 sentences in the range) |
| wall time / RTF | 60.7 s / 26.56x |
| cache files after | 313 (61 kept by the stop, plus 252 new) |
| `scribe validate` | valid |

The 64 cache hits are 3 more than the 61 files kept by the stop. The likely cause is repeated sentences that share one cache file; this was not checked.

## Concerns
- The per-chapter lines in scribe.log read "audio N cached, 0 rendered". They are counted after the orchestrator has filled the cache. The build summary, build_done and build_results.json are correct ("299 rendered"). Not changed here.
- A stop prints `build failed: build: stopped: ...` and exits 1. This is the existing stop wording, not changed here.
- The build never deletes the stop file (see the BuildStoppedError docstring in build.py). A leftover file stops the next build at once, so the caller must remove it.
- Two chapters, one run each. The RTF values here are not comparable with the 20-chapter RP3 numbers.
- Not run on the tablet. This is a PC-side check only.
