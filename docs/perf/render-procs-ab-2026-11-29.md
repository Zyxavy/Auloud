# RP3: full-range A/B, 2 worker processes x 4 threads vs Python fast

Date: 2026-11-29. Branch perf/render-levers. Follows D-216 (two processes with four threads is the lever).

## Setup
- Hardware: NVIDIA GeForce RTX 4050 Laptop GPU, 6141 MiB, Windows 11, CUDA execution provider.
- Book: Reverend Insanity (source sha256 004004d2...). Range: chapters 201-220 (20 chapters, 3046 sentences), none cached.
- Work roots: two empty temp roots, each holding only a copy of the book's script.json and cast.yaml. No cache or render folder was copied, and the owner's work dir was not written (no files under it changed today).
- Both `--plan` dry runs: 20 to render, 0 cached, 3046 sentences to render.
- Flags shared by both runs: `--chapters 201-220 --device cuda --emotion off --no-progress`.
- A: `--engine python --render-speed fast` (8 chapter workers).
- B: `--engine rust --workers 2 --worker-threads 4` (2 processes x 4 threads), with `SCRIBE_ORCHESTRATOR` pinned to the release build.
- One run each, run in sequence with a 2 minute cool-down. Neither run hit the 90 minute cap.
- GPU sampled with `nvidia-smi --query-gpu=timestamp,utilization.gpu,memory.used --format=csv,noheader,nounits -lms 2000` for each run window.

## Results
| Metric | A: python fast | B: rust 2x4 |
|---|---|---|
| Exit code | 0 | 0 |
| Wall time (scribe summary) | 882.3 s | 669.5 s |
| Total audio | 16610.5 s | 16604.5 s |
| Real-time factor | 18.83x | 24.80x |
| Sentences per second (3046 total) | 3.45 | 4.55 |
| Peak VRAM | 3557 MiB | 5282 MiB |
| Mean GPU utilization (run window) | 46.9% | 87.2% |
| `scribe validate` | valid | valid |

- Speed ratio B / A: 1.32x on wall time (1.32x on RTF). Threshold from the RP3 plan: 1.25x.
- Per-chapter duration_ms, A against B, all 20 chapters: largest difference 0.14% (chapter 207), mean absolute difference 0.05%. Threshold: 3%.
- Cache files written: 2982 in each root (A: 2987 renders plus 59 in-run cache hits; B: 2982 renders plus 64 in-run cache hits).

## Recommendation
B reaches 1.32x A with a valid bundle, which meets the rule (B >= 1.25x A with a valid bundle). Recommend the 2x4 Rust path for 6 GB cards as an opt-in. Keep Python fast as the default: this was one run each on one book, and a repeat run should confirm the ratio before any default change.

Headroom: B peaks at 5282 MiB of 6141 MiB, about 860 MiB spare, so other GPU users on a 6 GB card could push it into trouble.

## Concerns found (not fixed in this task)
- Rust path accounting: the scribe summary and scribe.log report "3046 cached, 0 rendered" for B, and the events JSONL has null fields for every sentence. build_results.json shows 2982 cache_hit false, so audio was rendered. Fix before using the progress UI with the Rust path.
- `rust_engine.find_orchestrator_binary()` checks `scribe-rs/target/debug` before `release`. Without `SCRIBE_ORCHESTRATOR`, `--engine rust` used a stale debug binary here.
- Needs device test: none. This is a PC measurement; nothing ran on the tablet.
