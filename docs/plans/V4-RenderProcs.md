# Render processes x threads Implementation Plan (D-216, issue #38)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task.

**Goal:** Let `scribe build --engine rust --workers 2 --worker-threads 4` run 2 worker processes, each synthesizing a batch's sentences on 4 threads over its one model session (measured 1.51x over Python `fast` on the RTX 4050), then prove it on a full range.

**Architecture:** `scribe/worker.py` gains `--threads N` (default 1 = today's serial loop). The Rust orchestrator gains `--worker-threads N` (default 1) and passes it to every worker it spawns. `scribe/rust_engine.py` and the `build` CLI pass it through. No protocol change, no manifest change, no new dependency.

**Tech Stack:** Python 3.11 (scribe), Rust (scribe-rs/scribe-orchestrator), onnxruntime CUDA.

**Spec:** docs/DECISIONS.md D-216 and docs/perf/render-levers-2026-11-28.md; issue #38.

**Branch:** perf/render-levers.

## Global Constraints

- Default behavior unchanged: worker threads default to 1 everywhere; Python engine path untouched.
- No new dependency; no protocol or manifest field change (docs/15-OrchestratorProtocol.md stays valid; add one line documenting the new worker argument).
- Python Scribe stays canonical; the Rust side only passes the number through.
- No em-dashes and no arrow characters. Commits: subject `RP<n>: <summary>`, NO Co-Authored-By or Claude attribution lines. Never stage scribe/tmp/ or bench_ort_profile_*.json.
- Cargo via PowerShell only (Git Bash link shadows MSVC link.exe). Scribe tests: `uv run pytest <path> -q` from scribe/ (known unrelated failure: tests/test_packaging.py::test_force_include_covers_every_flat_module).
- Valid thread count: 1..8 (reject others with a clear error at the CLI and in worker.py).

## Review Focus

1. Results must stay in item order and the batch must still abort on the first synthesis error (same `batch_error` frame as today).
2. Concurrent get_or_synth on one engine and one cache dir must not corrupt or double-count cache entries (FU14 made reads lock-free; writes are atomic).
3. Duplicate sentence texts inside one batch must not race into two writes of the same key with a torn file.
4. A thread count above 1 must not change any audio or cache key (same key function, same engine).
5. Stop/shutdown: a worker with threads must still exit on stdin EOF and on shutdown.

---

### Task 1: RP1 worker.py synthesizes a batch on N threads

**Files:** Modify scribe/worker.py (`_synth_batch` ~L97-L130, argparse in `main` ~L140); Test scribe/tests/test_worker_proto.py (or a new scribe/tests/test_worker_threads.py).

**Interfaces:** Produces worker CLI flag `--threads N` (int, default 1, 1..8). `_synth_batch(engine, cache_dir, frame, threads=1) -> tuple[list[dict], str | None]`.

- [ ] Tests (fake engine with a sleep and a concurrency counter, real cache dir under tmp_path):
  - `threads1_matches_serial`: same results list as today for a 6-item batch.
  - `threads4_runs_concurrently_and_keeps_order`: max concurrent synth calls >= 2, results sorted by item index, identical cache keys to the serial run.
  - `threads4_first_error_aborts_batch`: one item raises; returns ([], message) like today.
  - `duplicate_text_in_batch_is_safe`: two items with the same text/voice/speed: both results point at one valid cache file; no temp files left.
  - `bad_thread_count_rejected`: --threads 0 and 9 exit non-zero with a message.
- [ ] Implement with concurrent.futures.ThreadPoolExecutor(max_workers=threads) when threads > 1; threads == 1 keeps the existing loop unchanged. On the first exception, stop submitting and return the error after in-flight items finish.
- [ ] Commit body: "Part of #38".

### Task 2: RP2 orchestrator and CLI pass --worker-threads through

**Files:** scribe-rs/scribe-orchestrator/src/main.rs (Args ~L22, spawn_workers ~L266-L280), its tests; scribe/rust_engine.py (signature ~L45, cmd ~L74); scribe/cli.py build options (~L666) and the call into the build (~L783); scribe/build.py where orchestration=rust calls rust_engine (pass through); docs/15-OrchestratorProtocol.md (one line: the worker accepts --threads); tests.

- [ ] Rust: `--worker-threads` (usize, default 1); spawn_workers adds `--threads N` to each worker command. Test: extract the worker argv builder into a pure function and assert it contains ["--threads", "4"] for 4 and omits nothing else; existing happy_run and failure_run tests pass (fake worker must accept and ignore --threads).
- [ ] Python: rust_engine.run(..., worker_threads: int = 1) adds "--worker-threads", str(n) to cmd. CLI `--worker-threads N` (default 1, 1..8, only meaningful with --engine rust: with --engine python and N > 1, print a one-line notice and ignore). Tests: the cmd list built by rust_engine contains the flag (monkeypatch Popen / find_orchestrator_binary as existing tests do); CLI rejects 0 and 9.
- [ ] Commit body: "Part of #38".

### Task 3: RP3 full-range A/B (measurement, no code)

**Files:** Create docs/perf/render-procs-ab-2026-11-29.md; modify docs/DECISIONS.md (append D-217 with the numbers and the recommendation).

- [ ] Book: Reverend Insanity (work dir D:/Projects/Auloud/scribe/.scribe/d87f326b-4bc2-55e3-9899-c7d0d16424cc). Range: 20 chapters that are NOT cached yet (start at 201; confirm with the --plan dry run that they are uncached).
- [ ] Never write into the owner's work dir or cache. Make two separate temp work roots (A and B) under the system temp dir; copy into each only the book folder's script.json, cast.yaml and any other non-cache files the build needs (not cache/, not render/). Build into temp out dirs.
- [ ] Run A: `--engine python --render-speed fast`. Run B: `--engine rust --workers 2 --worker-threads 4`. Same chapters, same device, emotion off, one after the other with a 2 minute cool-down; record wall s, total audio s, RTF, sentences/s, peak VRAM and mean GPU util (nvidia-smi sampled every 2 s in the background), and whether each produced a valid bundle (`uv run python cli.py validate <out>`).
- [ ] Sanity: per-chapter duration_ms of A vs B within 3% (CUDA is not bit-identical).
- [ ] Doc + D-217: facts, then a recommendation line: if B >= 1.25x A with a valid bundle, recommend B for 6 GB cards; else record why not. Commit "RP3: full-range A/B of 2x4 worker processes vs python fast" (no attribution).
- [ ] Delete the two temp work roots and out dirs afterwards (they are probe output created by this task).

### Task 4: RP4 pick the newest orchestrator binary

**Files:** scribe/rust_engine.py (find_orchestrator_binary ~L21-L34); scribe/tests/test_rust_engine.py.

- [ ] SCRIBE_ORCHESTRATOR still wins when it points at a file. Otherwise collect every existing candidate (both target dirs, both debug and release, exe name scribe-orchestrator.exe on Windows and scribe-orchestrator elsewhere) and return the one with the newest modification time; fall back to shutil.which.
- [ ] Tests (tmp_path fake tree, monkeypatch the package path or factor the candidate list into a helper taking a root): newer release beats older debug; newer debug beats older release; env var beats both; none found returns which() result.
- [ ] Commit "RP4: use the newest orchestrator binary" with body "Part of #38" (no attribution).
