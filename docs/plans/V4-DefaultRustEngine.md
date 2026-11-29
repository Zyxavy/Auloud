# Default render engine: Rust 2x4, VRAM-sized (#38, #39) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task.

**Goal:** `scribe build` (CLI and desktop UI) renders with the Rust orchestrator in a VRAM-sized layout by default (2 processes x 4 threads on a 6 GB card, D-217), falls back to the Python engine when Rust or CUDA is unavailable, and keeps progress, pause and summaries working.

**Architecture:** A new `--engine auto` default resolved in the CLI. Layout comes from free VRAM (pure function + nvidia-smi probe). The Rust path translates orchestrator progress into a proper event type, reports rendered counts, and honors the stop file. Python engine and explicit `--engine python|rust` unchanged.

**Spec:** owner decision 2026-11-29 ("make that as the default"); D-217; issues #38 and #39. Logged as D-218 (supersedes the D-209 note and D-207's "Python stays the default" for the engine choice only; Python Scribe stays canonical for all logic).

**Branch:** feat/default-rust-engine (from perf/render-levers).

## Global Constraints

- Python Scribe stays canonical: the Rust orchestrator only drives synthesis; no cast, attribution, spec or validation logic moves.
- No new dependency. GPU queries use nvidia-smi via subprocess with a timeout (cli.py ~L433 already does this for the doctor check; reuse that style).
- Explicit flags always win: `--engine python`, `--engine rust`, `--workers`, `--worker-threads`.
- Tests stay hermetic: nothing in the test suite may start the real orchestrator or a GPU unless the test is explicitly about that (`tests/test_rust_engine.py` and the orchestrator e2e tests).
- No em-dashes, no arrow characters. Commits: subject `DE<n>: <summary>`, NO Co-Authored-By or Claude attribution lines. Never stage scribe/tmp/ or bench_ort_profile_*.json.
- Cargo via PowerShell only. Scribe tests from scribe/: `uv run pytest <path> -q`; the full suite once per task (known unrelated failure: tests/test_packaging.py::test_force_include_covers_every_flat_module).

## Review Focus

1. A 4 GB or smaller card, or no NVIDIA GPU: auto must pick Python, never an OOM-ing Rust layout.
2. The desktop UI passes `--render-speed balanced` (scribe/ui/jobs.py ~L1043): with auto/rust this must not mean 4 Rust workers.
3. Pause (stop file) during a Rust render stops synthesis within a few seconds; resume picks up from the cache.
4. events.jsonl never contains all-null records; the UI progress keeps moving during the Rust synthesis phase.
5. Existing CLI tests that inject a fake engine keep using the Python path.

---

### Task 1: DE1 VRAM-sized Rust layout (#38)

**Files:** scribe/rust_engine.py; scribe/tests/test_rust_engine.py.

**Interfaces (produces):**
- `PER_WORKER_MB = 2700`, `VRAM_HEADROOM_MB = 800`, `DEFAULT_WORKER_THREADS = 4`, `MAX_RUST_WORKERS = 4` (from D-217: 5282 MiB peak for 2 workers x 4 threads).
- `free_vram_mb() -> int | None`: `nvidia-smi --query-gpu=memory.free --format=csv,noheader,nounits`, first GPU, 10 s timeout, None on any failure or when nvidia-smi is missing.
- `plan_rust_layout(free_mb: int | None) -> tuple[int, int] | None`: None when free_mb is None or free_mb - VRAM_HEADROOM_MB < PER_WORKER_MB; else (workers, DEFAULT_WORKER_THREADS) with workers = clamp((free_mb - VRAM_HEADROOM_MB) // PER_WORKER_MB, 1, MAX_RUST_WORKERS).
- `fit_workers(requested: int, free_mb: int | None) -> tuple[int, str | None]`: for explicit --workers with the Rust engine: returns (requested, None) when it fits or VRAM is unknown, else (largest fitting count, min 1) and a one-line warning.

- [ ] Tests: plan_rust_layout(None) is None; (3000) None; (6141) == (2, 4); (11000) == (3, 4); (24000) == (4, 4); fit_workers(8, 6141) == (2, warning mentioning VRAM); fit_workers(2, 6141) == (2, None); fit_workers(3, None) == (3, None); free_vram_mb returns None when the subprocess raises or prints garbage (monkeypatch subprocess.run).
- [ ] Commit body "Part of #38".

### Task 2: DE2 Rust progress events, rendered counts and pause (#39)

**Files:** scribe/rust_engine.py (run_rust_build), scribe/progress.py (event type), scribe/build.py (summary counts where the rust path returns), scribe/ui/jobs.py or books.py only if the UI must learn the new event type; tests.

- [ ] Orchestrator stdout `progress` objects ({done, total, rtf, eta_s, cache_hit_rate}) become a proper event `{"event": "synth_progress", "done", "total", "rtf", "eta_s"}` made with progress.make_event (or a sibling helper) so JsonlProgressWriter never writes null records. `state` lines are not forwarded as progress. Test: feed fake orchestrator lines through run_rust_build with a fake Popen and assert the listener got synth_progress events with non-null done/total and no null-only record.
- [ ] Check how the UI reads events (scribe/ui/jobs.py ~L186 last event, ~L1575 chapter; scribe/ui/books.py ~L251) and make sure a synth_progress last-event shows progress (done/total) instead of breaking or showing nothing; test with a synthetic events.jsonl.
- [ ] Rendered counts: after the orchestrator finishes, count results with cache_hit false from build_results.json and report them as rendered in the build summary and scribe.log (instead of "0 rendered"); test.
- [ ] Pause: run_rust_build takes `stopped_fn: Callable[[], bool] | None`; while reading stdout it checks stopped_fn at least every 2 s (use a reader thread or poll with a timeout so a silent orchestrator does not block the check); on stop it terminates the orchestrator (proc.terminate, then kill after 5 s) and raises the same stop exception the Python path raises (find it in build.py, the stop_file handling) so the build ends as "stopped" with no bundle and the cache intact. build.py passes its existing stopped_fn. Test with a fake Popen that never ends and a stop flag set after 0.2 s.
- [ ] Commit body "Fixes #39" if all three parts are done, else "Part of #39".

### Task 3: DE3 --engine auto becomes the default

**Files:** scribe/cli.py (build options ~L637, resolution ~L723-L750), scribe/tests/conftest.py (hermetic fixture), docs/DECISIONS.md (D-218), README.md (one paragraph), docs/api.md if it documents build flags.

- [ ] `--engine` accepts auto|python|rust, default "auto". Resolution (pure, testable `resolve_engine(requested, device, binary, free_mb, explicit_workers, explicit_threads) -> (engine, workers, threads, note)`):
  - python and rust explicit: unchanged behavior, except rust with no explicit --workers/--worker-threads uses plan_rust_layout (or 1 worker x 4 threads when VRAM is unknown) instead of the --render-speed tier, and explicit --workers is passed through fit_workers.
  - auto: rust with plan_rust_layout(free_vram_mb()) when the orchestrator binary is found, device is not "cpu", and the layout is not None; otherwise python with today's --render-speed tier. --render-speed slow forces python 1 worker (keeps "slow = today's serial render").
  - Print exactly one line naming the choice and why, e.g. "engine: rust 2 workers x 4 threads (5.9 GB free VRAM)" or "engine: python fast (no orchestrator binary)".
- [ ] conftest.py autouse fixture: monkeypatch rust_engine.find_orchestrator_binary to return None for every test unless the test is marked `@pytest.mark.real_orchestrator` (register the marker in pyproject's pytest markers); tests/test_rust_engine.py tests that need the real function opt in. Result: CLI tests with fake engines keep the Python path.
- [ ] Tests for resolve_engine: auto with binary + 6141 MB -> rust (2, 4); auto with no binary -> python; auto with device cpu -> python; auto with 3000 MB -> python; auto + slow -> python; rust explicit + VRAM unknown -> (1, 4); explicit --workers 8 on 6141 -> 2 with warning; explicit python ignores VRAM.
- [ ] D-218 in DECISIONS.md: owner decision, the resolution rules, the measured basis (D-217), what it supersedes, and revisit-when (a repeat A/B, other GPUs, Linux).
- [ ] Full scribe suite once.

### Task 4: DE4 smoke run of the new default (measurement, no code)

- [ ] Rebuild the release orchestrator (PowerShell cargo build --release -p scribe-orchestrator).
- [ ] In a temp work root (copy only script.json and cast.yaml of the Reverend Insanity work dir, as RP3 did; never write the owner's work dir or cache), run `uv run --no-sync python cli.py build <epub> --work-dir <tmp> --out-dir <tmp>/out --chapters 221-222 --events-jsonl <tmp>/events.jsonl` with NO engine flags. Confirm: the engine line says rust 2 x 4 (or explain the VRAM figure); summary shows rendered > 0; events.jsonl has synth_progress records and no all-null record; bundle validates.
- [ ] Pause check: start the same build on chapters 223-224 in a second temp root, create the stop file after ~20 s, confirm the build ends as stopped within ~10 s, no bundle, cache files present; rerun without the stop file and confirm it completes and reports cache hits for the already rendered sentences.
- [ ] Record results in docs/perf/default-engine-smoke-2026-11-29.md; commit "DE4: smoke run of the auto engine default" (no attribution). Delete the temp roots.
