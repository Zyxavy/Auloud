# Desktop range benchmark

[WP3](https://github.com/Zyxavy/Auloud/issues/53) measures how long someone waits for a selected range. Use a Windows release build with the matching packaged CPU helper, release orchestrator, bundled ffmpeg, and working GPU overlay. The harness opens the native app, drives its WebView2 controls with the desktop project's Playwright, and uses the packaged CLI for an independent validation.

## Windows baseline, 15-16 December 2026

All 54 measured exports passed validation. The [individual runs](desktop-ranges.jsonl) include three trials per cell. The table gives median seconds to the first validated chapter and to the validated export, with the export minimum and maximum in parentheses. A reused chapter can finish first.

| Selection | GPU first | GPU export | CPU first | CPU export |
| --- | ---: | ---: | ---: | ---: |
| 201 cold | 8.16 | 9.19 (9.00–9.23) | 5.27 | 6.24 (5.58–7.26) |
| 201 warm | 2.85 | 3.96 (3.81–4.25) | 2.56 | 3.52 (3.21–3.86) |
| 201-205 cold | 9.49 | 13.74 (12.81–14.98) | 7.54 | 11.49 (10.88–14.08) |
| 201-205 warm | 2.98 | 6.84 (6.83–7.07) | 2.55 | 5.21 (5.16–5.43) |
| 201-220 cold | 14.13 | 29.55 (22.28–47.17) | 9.26 | 27.26 (22.87–44.07) |
| 201-220 warm | 3.26 | 16.79 (10.81–27.64) | 2.58 | 11.44 (10.94–12.78) |
| 211-230 overlap | 3.48 | 24.15 (22.40–38.45) | 2.54 | 17.20 (16.67–29.18) |
| Edit 215 in 211-230 | 3.85 | 20.79 (19.09–39.47) | 2.35 | 12.14 (11.96–20.40) |
| 201-220 pause/resume | 21.13 | 38.61 (35.07–39.14) | 12.41 | 30.77 (26.76–31.74) |

The host ran Windows 11 build 26300 with an Intel Core i5-13500HX (20 logical processors), 24 GB RAM and a GeForce RTX 4050 Laptop GPU (6 GB, driver 576.88). Scribe 0.1.0 used balanced speed. Automatic dispatch selected the release Rust orchestrator with two workers and four threads each. The CPU-only helper without the GPU overlay used Python with four chapter workers. The release app ran from an isolated directory with its packaged helper and a Windows-only PATH. Installation through NSIS on a clean GPU machine remains open.

The GPU single-chapter cold median included 3.46 s of model loading and 1.60 s of synthesis. Only one worker processed a frame. For 201-220 cold, the GPU runs had 490 sentence hits and 30 misses, with median selected throughput of 69.66x. CPU runs had 492 hits and 28 misses at 75.51x. The repeated prose and different amounts of work make these unsuitable for ranking backends. Cold GPU times varied by more than the 10% adoption threshold. No performance change was tested.

Warm GPU runs for 201-220 had zero synthesis calls. Private validation covered a median 5.25 s and the final independent validation took 4.45 s. Overlap reused 211-220. Each edit rebuilt only 215 with one miss and 25 hits. The rebuilt chapter passed its check after a median 12.92 s on GPU and 4.39 s on CPU. Median time from Pause to the paused state was 0.64 s on GPU and 1.21 s on CPU.

The pilots exposed a Windows publication failure ([D-245](../DECISIONS.md#d-245-measure-range-rendering-through-verified-publication)) and an incorrect assumption about paragraph text in the edit driver. The measured set excludes those pilots. A CPU sequence with an interrupted memory sampler and a manually paused third-trial GPU sequence were rerun in full in fresh workspaces. The third trial ran several hours later. Host load was uncontrolled.

## Reproduce

Run from the repository root on an idle Windows PC. Install the existing Scribe development and desktop dependencies first. Supply the directory containing the release executable and its sibling `helper` folder, the Kokoro model directory, and a dedicated local app data directory containing `Auloud\gpu-overlay`. Use an isolated copy of the overlay. Close other instances of Scribe. Leave the PC on AC power and use a new output path.

```powershell
$app = 'C:\Bench\release\scribe-app.exe'
$models = 'C:\Bench\models'
$local = 'C:\Bench\local'
$out = 'C:\Bench\ranges-01'
uv run --directory scribe --extra ui python dev/bench_range.py --app $app --models $models --local $local --out $out --runs 3 --sizes 20 5 1 pause
uv run --directory scribe python dev/range_report.py $out
```

Use `--devices cpu --sizes 1 --runs 1` for a smoke check. The benchmark requires the repository test fixture generator. It creates a 231-chapter EPUB with numbered headings and 25 repetitions of one sentence per chapter. It drafts once, copies only the draft and models into fresh workspaces, and writes all jobs, traces, profiles and bundles under the output path. The script hash identifies an exact draft. The canonical hash of the chapter array ignores EPUB packaging timestamps and source identifiers.

Each trial alternates automatic GPU and CPU-only runs for each selection. Each device gets fresh workspaces for these four sequences.

| Selection | Checks in order |
| --- | --- |
| 201-220 | Cold, same range warm, then 211-230 with ten reused chapters. Change one sentence in the local script for chapter 215 and repeat 211-230. Only 215 should rebuild, with one cache miss. |
| 201-205 | Cold, then identical warm selection. |
| 201 | Cold, then identical warm selection. |
| 201-220 with Pause | Start cold. After the first cache write, click Pause, wait for the paused state, click Resume and validate the final export. |

Cold means an empty sentence cache and no prior chapter renders. The OS file cache remains warm. Repeated prose makes this a test of desktop startup, reuse, assembly, encoding and validation. A cold job can have many cache hits. Do not extrapolate selected-audio throughput to a novel with unique sentences.

## Read the results

The clock starts when the driver releases the prepared Make audio click after Check plan. The first validated chapter passes the private resume check, including the audio digest and sentence timings. This can be a reused chapter. `first_rebuilt_s` measures the first newly validated chapter separately. The writer validates the staged bundle before publication. The wall clock stops after the desktop job succeeds and the packaged `scribe validate` process exits successfully. `validate_s` covers that extra process including its startup. The harness checks the exported source indices separately. Job polling is every 50 ms. Pause latency includes observing the paused state. Total pause workflow time includes the interval before the driver clicks Resume.

`report.jsonl` starts with input and executable hashes. Each subsequent line describes a validated run. The report rejects incomplete matrices, unexpected chapter reuse, fallback silence, invalid jobs and automatic GPU runs that lack the expected worker evidence. The production app leaves tracing off unless `SCRIBE_RANGE_TRACE` points to an existing directory. Traces contain stage names, numeric measurements and IDs. Keep the workspace private because ordinary job logs, scripts and exports can contain book content.

- `selected_x` divides selected audio seconds, including reused chapters, by total wall seconds. Hits and misses cover sentence work on the successful attempt. Skipped chapters contribute neither. `synth_calls` counts completed engine calls across attempts, including separate clauses. `prior_calls` counts calls before Resume.
- Each stage pair gives elapsed seconds covered by at least one span and summed thread seconds. Stages overlap. Never add them to infer wall time. Assembly excludes nested sentence callbacks on the same thread. Cache reads and writes include FLAC decoding and encoding. Model spans cover engine resolution and worker creation of the model. Queue time runs from chapter submission to execution. Validation spans cover private chapter checks.
- Rust spans include worker startup and frame processing. Idle measures completed post-ready waits for protocol frames, including decoding. A killed worker can leave a span unfinished. `frame_workers` counts workers that finished at least one batch. CPU rendering uses chapter threads with no Rust protocol waits. A fully reused GPU selection can launch zero workers.
- Sampled RAM sums working sets of Scribe, Python, orchestrator and ffmpeg/ffprobe processes under the supplied installation. Shared pages can count twice. WebView2 and the test driver are excluded. VRAM is device-wide on NVIDIA GPU 0. Samples are separated by a 300 ms sleep plus collection time. Short peaks can fall between samples.

## Adoption rule

Compare candidates with the same backend, worker layout, hardware, models and chapter fingerprint. Alternate baseline and candidate trials. Require at least 10% lower median cold wall time, a change larger than run-to-run noise, and no material regression in warm runs, memory, sentence timing, validation or Pause. Track first-chapter and edit latency independently. The exploratory 28-30x target does not establish a throughput improvement.
