# Phase 5. Scribe worker lifetime

[Issue 65](https://github.com/Zyxavy/Auloud/issues/65) asked whether to keep Kokoro warm between jobs or move inference into Rust.

**Keep Python and shut down workers at job completion.** Reuse removes a second startup when the next edit arrives soon enough. Both paths still load the model for a cold job. A warm export makes no synthesis requests. A resident worker costs memory throughout that gap. The measurements below do not clear the [adoption rule](desktop-ranges.md#adoption-rule) of at least 10% less cold wall time beyond run-to-run variation, with no material regressions.

The existing worker already calls native ONNX Runtime. A Rust host would still need model loading, phonemization and the same inference. The current Windows supervisor owns its workers through the job object. Extending their lifetime would also require new ownership for cancellation, pause, crashes, model changes and eviction. We stopped after the Python comparison. No Rust inference prototype, dependency, persistent service or production switch was added. CPU fallback and the bundle contract are unchanged.

## Paired worker experiment

Baseline `d919619`. Both sides use the same worker code and probe at `7892057`. The restart side closes after every miss-bearing job. The candidate keeps the same child for the edit. Five pairs alternate which side goes first. Each gets a new FLAC cache, one worker, four threads, the same four short English sentences, speed 1 and one protocol batch per miss-bearing job. Cold has four misses with af_heart. Warm has four hits. Edit changes just the last voice to am_adam after a 15 s wait. Each reuse trial then waits for a real 20 s eviction. Timed requests exclude these waits, sampling and comparisons.

All times are seconds, median (minimum to maximum). Startup spans process launch through the ready reply. ONNX counts overlapping session calls once. Reply includes the cache lookup and any startup. Total adds synchronous shutdown for restart. Reuse pays shutdown later. Warm measures the cache lookup only. The [CPU data](phase5-cpu.json) and [CUDA data](phase5-cuda.json) include raw times, process IDs, actual session providers, phonemes, speech keys, decoded PCM hashes, durations and memory samples.

| Device | Policy | Request | Startup | ONNX | Reply | Total |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| cpu | restart | cold | 5.39 (4.49–5.50) | 7.66 (7.00–9.87) | 13.94 (13.30–16.30) | 14.21 (13.50–16.64) |
| cpu | restart | warm | 0.0000 (0.0000–0.0000) | 0.0000 (0.0000–0.0000) | 0.0125 (0.0056–0.0215) | 0.0125 (0.0056–0.0215) |
| cpu | restart | edit | 5.66 (5.33–6.38) | 5.72 (5.65–6.31) | 12.14 (11.85–13.95) | 12.41 (12.11–14.27) |
| cpu | reuse | cold | 5.49 (5.37–5.77) | 8.36 (7.50–9.22) | 14.47 (13.84–15.98) | 14.47 (13.84–15.98) |
| cpu | reuse | warm | 0.0000 (0.0000–0.0000) | 0.0000 (0.0000–0.0000) | 0.0133 (0.0041–0.0178) | 0.0133 (0.0041–0.0178) |
| cpu | reuse | edit | 0.00 (0.00–0.00) | 6.10 (5.66–7.45) | 6.17 (5.73–7.53) | 6.17 (5.73–7.53) |
| cuda | restart | cold | 6.12 (5.58–7.25) | 2.84 (2.61–4.07) | 9.80 (9.00–11.93) | 10.56 (9.73–12.71) |
| cuda | restart | warm | 0.0000 (0.0000–0.0000) | 0.0000 (0.0000–0.0000) | 0.0125 (0.0070–0.0139) | 0.0125 (0.0070–0.0139) |
| cuda | restart | edit | 6.03 (5.34–6.09) | 2.00 (1.98–2.05) | 8.91 (8.17–9.03) | 9.69 (8.90–9.71) |
| cuda | reuse | cold | 5.86 (5.79–6.43) | 2.90 (2.83–3.00) | 9.65 (9.63–10.27) | 9.65 (9.63–10.27) |
| cuda | reuse | warm | 0.0000 (0.0000–0.0000) | 0.0000 (0.0000–0.0000) | 0.0085 (0.0034–0.0104) | 0.0085 (0.0034–0.0104) |
| cuda | reuse | edit | 0.00 (0.00–0.00) | 0.96 (0.79–0.99) | 1.04 (0.85–1.04) | 1.04 (0.85–1.04) |

**The exact PCM test failed on both devices.** All paired cache keys, phoneme strings and session providers matched. All 20 newly generated cold sentences per device had different decoded PCM hashes across sides, even though both cold workers were fresh. Two CPU sentences and one CUDA sentence differed in duration by 10 ms. All five newly generated edits per device matched duration and differed in PCM. Each warm cache reproduced its own cold output exactly, carrying the original between-run differences into the warm comparisons. Both commands therefore exited nonzero after saving all five pairs. These differences alone do not establish a perceptible quality change or attribute the variation to reuse. No listening panel was run.

The median edit reply fell from 12.14 to 6.17 s on CPU and from 8.91 to 1.04 s on CUDA. This is a worker-only result. Cold CPU replies slowed slightly and cold CUDA replies improved by 1.5% with overlapping ranges. Idle resident memory was 581 MiB (555 to 587) on CPU and 1,070 MiB (966 to 1,102) on CUDA. GPU-wide usage sampled after the edit was 1,215 MiB (1,213 to 2,237), with zero reported before launch and after eviction. Deferred shutdown took 0.18 s (0.16 to 0.25) on CPU and 0.72 s (0.68 to 0.81) on CUDA. The CUDA runtime emitted ScatterND warnings about duplicate indices. No causal link to the timing drift was established.

## Packaged desktop baseline

These are five runs per backend of the existing release, without a reuse candidate in the app. [Raw ranges](phase5-desktop.jsonl) and [pause trials](phase5-pause.jsonl) include app, orchestrator, source, chapter and model hashes. The packaged helper from Phase 2 predates Phase 4 validation changes. Its worker, Kokoro, native audio wrapper and build sources match the baseline. The worker probe runs from the development environment. Do not subtract its timings from desktop measurements.

A generated 231-chapter EPUB repeats the same prose. Cold exports 201 through 220 with an empty project cache, warm repeats that selection, overlap exports 211 through 230, then one sentence changes in chapter 215. Cold had only 22 misses across 520 sentences. Auto uses the CUDA release orchestrator with two workers and four threads each for full cold runs. CPU uses Python in process. Their different execution paths preclude a direct speed comparison.

First is the earliest privately validated chapter, the available proxy for preview readiness. It may be reused. New is the first rebuilt chapter after any resume. No audible preview was timed. Wall includes independent packaged validation, shown separately. RAM is sampled summed working sets in MiB, excluding WebView and potentially counting shared pages twice. VRAM is device-wide MiB. Sampling may miss short peaks.

| Run | First (s) | New (s) | Wall (s) | Validation (s) | RAM | VRAM |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| auto-cold | 6.09 (5.70–13.11) | 6.09 (5.70–13.11) | 18.81 (18.64–26.49) | 5.46 (4.89–6.42) | 2403 (2379–2422) | 2944 (2362–3388) |
| auto-edit | 1.14 (1.04–1.31) | 6.42 (5.84–6.95) | 13.70 (12.96–14.82) | 5.35 (4.61–6.05) | 1190 (1175–1199) | 623 (621–661) |
| auto-overlap | 1.09 (0.98–1.16) | 6.37 (5.84–6.47) | 15.56 (14.86–17.84) | 5.40 (4.40–6.47) | 2350 (2335–2361) | 1314 (1302–1818) |
| auto-warm | 1.18 (1.02–1.32) | n/a | 10.03 (9.71–11.28) | 5.53 (5.17–6.19) | 236 (222–251) | 0 (0–0) |
| auto-pause | 8.79 (8.66–8.95) | 8.79 (8.66–8.95) | 24.38 (23.26–24.50) | 5.55 (5.35–5.69) | 2359 (2335–2376) | 2884 (1882–2948) |
| cpu-cold | 5.89 (5.27–6.31) | 5.89 (5.27–6.31) | 21.17 (19.50–22.10) | 5.69 (5.42–7.07) | 809 (808–811) | 0 (0–0) |
| cpu-edit | 0.77 (0.68–0.86) | 3.79 (3.53–4.09) | 10.67 (10.44–11.59) | 5.20 (4.29–5.35) | 652 (643–655) | 0 (0–0) |
| cpu-overlap | 0.71 (0.69–0.83) | 4.75 (4.62–5.17) | 15.00 (14.64–15.89) | 5.49 (5.28–5.55) | 822 (820–830) | 0 (0–0) |
| cpu-warm | 0.76 (0.72–0.80) | n/a | 8.60 (8.02–9.02) | 5.35 (4.67–5.58) | 220 (204–247) | 0 (0–0) |
| cpu-pause | 9.95 (9.57–10.30) | 9.95 (9.57–10.30) | 24.23 (24.06–24.80) | 5.41 (5.32–5.51) | 794 (765–810) | 0 (0–0) |

- Warm preserved text and timing and made zero synthesis calls. Each edit had one miss. After the last overlap synthesis, publication took 4.19 s (3.86 to 4.72) on auto and 3.14 s (2.94 to 3.25) on CPU. The next measured click came after 12.73 s (11.25 to 15.06) and 11.77 s (11.45 to 12.13), including external validation and driver time. This motivated the 15 s edit delay. A two-second timeout would expire before publication here.
- The decoded chapter 215 hashes differed across all five fresh runs on each device, both before and after the edit. Compared with trial one, the largest boundary change on CPU was 22 ms cold and 60 ms edited. Auto trial two moved a boundary by 3,542 ms, including on its own unchanged warm repeat relative to trial one. Other auto trials differed by at most 22 ms. The outlier remains in the results. This happened on the packaged baseline and needs investigation before using exact audio equality as a migration gate.
- Pause after the first FLAC took 0.278 s (0.235 to 0.287) on auto and 0.249 s (0.233 to 0.336) on CPU. Resume through validation took 17.44 s (16.46 to 17.66) and 18.65 s (18.28 to 19.02). All ten completed. On resume, cached speech can supply a whole rebuilt chapter. The report checks dispatch against remaining frames, chapter membership and miss counts.
- Three excluded attempts at auto trial four are outside the five complete series. One failed publication with Windows access denied. Two successful exports lacked the first 243 and 313 ms of memory coverage. The driver now waits for the sampler file. The replacement used the original EPUB and script in a clean workspace and passed all checks.

## Reproduce

Windows 11, Core i5-13500HX, 20 logical processors, 24 GB RAM, RTX 4050 Laptop 6,141 MiB, NVIDIA 576.88, kokoro-onnx 0.6.1. Run serially from `scribe/` with fresh output directories. Set `$app` to the release executable and `$local` to isolated local app data with the CUDA overlay as in the [desktop setup](desktop-ranges.md).

```powershell
foreach ($device in 'cpu','cuda') {
    uv run --locked --extra ui python dev/bench_worker_reuse.py --models models --device $device --output "../logs/phase5-worker-$device" --pairs 5 --idle-seconds 20 --edit-delay 15
}
uv run --locked --extra ui python dev/bench_range.py --app $app --models models --local $local --out ../logs/phase5-ranges --runs 5 --sizes 20
uv run --locked --extra ui python -m dev.worker_ranges ../logs/phase5-ranges --ffmpeg (Join-Path (Split-Path $app) 'helper/ffmpeg/ffmpeg.exe')
uv run --locked --extra ui python dev/bench_range.py --app $app --models models --local $local --out ../logs/phase5-pause --runs 5 --sizes pause
uv run --locked --extra ui python dev/range_report.py ../logs/phase5-pause
```

## Verification

- From the root, `./scripts/verify.ps1 scribe -Shard 1/3`, along with the corresponding 2/3 and 3/3 shards, covered all 101 files. The wheel built. 1,434 tests passed. Two skipped for missing symlink privileges and the optional en_US-lessac-low Piper pair. Tests include worker death, restart, provider rejection, eviction, preserving failed pairs, and resume dispatch.
- In `scribe/`, `uv run --locked --extra ui ruff format --check` and `uv run --locked --extra ui ruff check` passed on `dev/bench_range.py`, `dev/range_report.py`, `dev/bench_worker_reuse.py`, `dev/worker_ranges.py`, `tests/test_bench_worker_reuse.py` and `tests/test_worker_ranges.py`.
- `./scripts/verify.ps1 desktop` passed, including 89 Chromium tests. In `scribe-rs/`, `cargo fmt --all -- --check`, `cargo clippy --workspace --all-targets --locked -- -D warnings`, `cargo test --workspace --locked` (177 passed) and `cargo deny check` passed. Both ignored probes passed separately with `cargo test --locked -p scribe-client --test live_helper -- --ignored --nocapture` and `cargo test --release --locked -p scribe-ui --test cast_table_probe -- --ignored --nocapture`. The live test used AULOUD_TEST_HELPER pointing to the Scribe virtual environment's Python and AULOUD_TEST_MODELS pointing to scribe/models.
- `git diff --check d919619` passed. No Player code was affected. The release comparison is specific to this Windows host.
