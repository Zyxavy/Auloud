# GPU batch dispatch

[WP4](https://github.com/Zyxavy/Auloud/issues/54) asks whether the next free worker should take the next batch. Fixed dispatch remains the default. Set `SCRIBE_DISPATCH=shared` in the environment of a new Scribe process to try shared dispatch. Both modes use the existing GPU memory budget and 32-sentence frames.

## Windows results, 16 December 2026

Keep fixed dispatch. Shared dispatch cut the median cold export time by 0.23 seconds, or 0.7%. That falls below the 10% adoption threshold and within the variation between runs. All 80 [measured exports](dispatch.jsonl) passed validation. Each row below gives the median of five runs per mode on the WP3 RTX 4050 laptop. Each cell lists fixed first and shared second. Export times include the independent validator.

| Selection | Export seconds | First chapter seconds | Selected audio per wall second | Idle worker seconds | Peak RAM MiB | Peak VRAM MiB |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 201-220 cold | 31.58 / 31.35 | 10.95 / 11.16 | 65.19 / 65.67 | 0.013 / 0.011 | 3104 / 3104 | 5351 / 5351 |
| 201-220 warm | 22.50 / 22.33 | 3.19 / 2.89 | 91.51 / 92.19 | No frames | 1149 / 1150 | 684 / 684 |
| 211-230 overlap | 29.05 / 27.51 | 3.09 / 3.08 | 71.00 / 74.95 | 0.011 / 0.023 | 2986 / 2990 | 1987 / 1989 |
| Edit 215 | 26.50 / 26.30 | 2.94 / 3.09 | 77.77 / 78.39 | 1.06 / 0.98 | 2225 / 2248 | 1367 / 1637 |
| Uneven dialogue | 30.98 / 29.10 | 24.14 / 22.24 | 15.71 / 16.72 | 15.86 / 4.45 | 3034 / 3253 | 3165 / 5351 |
| 201 cold | 10.33 / 10.18 | 8.32 / 8.45 | 9.95 / 10.10 | 1.81 / 1.80 | 2212 / 2241 | 3020 / 3016 |
| 201 warm | 5.24 / 4.92 | 3.20 / 2.85 | 19.62 / 20.89 | No frames | 1139 / 1154 | 684 / 684 |
| Pause and resume | 40.17 / 38.92 | 18.73 / 18.88 | 51.25 / 52.91 | Interrupted | 3097 / 3099 | 5357 / 5353 |

Cold exports ranged from 28.10 to 39.16 seconds with fixed dispatch and 28.86 to 35.38 with shared dispatch. Fixed workers spent a median 4.20 seconds processing frames in parallel or alone. The independent validator took 9.49 seconds. With only 0.013 worker seconds idle, redistributing the same frames has little room to improve the cold result. Overlap reused chapters 211 through 220. The edit rebuilt only 215. Median time to pause was 0.37 seconds for fixed and 0.43 for shared.

The uneven dialogue case kept the draft's narrator voice. It changed sentence lengths and cache reuse. Shared dispatch reduced idle time, but median peak VRAM rose by 2186 MiB. Export times ranged from 28.95 to 31.85 seconds for fixed and 28.30 to 33.19 for shared. The three long frames cannot split evenly between two workers. A cost model would still leave one worker with two long frames.

All selected sentence IDs and text matched the draft. Every exported timeline passed validation. Fresh synthesis varied across runs. The largest paired sentence boundary difference was 22 ms for the cold 20 chapters and 509 ms for dialogue. Dialogue boundaries also varied by up to 360 ms between fixed runs and 357 ms between shared runs. These comparisons do not establish identical audio or a scheduling cause for the timing differences.

The first pair overlapped the Scribe suite. We excluded and reran two sequences when low free VRAM selected Python, and one when Windows briefly locked the job status file. The driver now reports backend changes and retries a locked status read within its polling deadline. One empty memory sample came after the app exited, outside the measured interval. All measured jobs had memory coverage. The release app ran in an isolated directory with a freshly packaged helper and the WP3 GPU overlay. Clean-machine installer verification remains part of WP3.

## Work and memory limits

Fixed dispatch assigns every other batch to each of two workers. Shared dispatch gives the next batch number to whichever worker asks first. Each worker builds one frame at a time from the selected chapter manifest. A worker can claim another frame only after the previous reply passes its version, request ID, batch ID and sentence ID checks. Results carry cache paths. The orchestrator sorts them by sentence within each chapter and writes chapters in manifest order.

Python submits at most one chapter per render thread. Two encoder slots limit how many assembled chapters can wait in the encoder pool or run there. A render thread can also hold one chapter while it waits for a slot. This bounds the number of retained chapters. Memory in bytes still depends on chapter length, temporary gain buffers and model memory.

## Repeat the comparison

Use the [WP3 Windows setup](desktop-ranges.md#reproduce) with the rebuilt release helper. Choose a new output directory. Close other Scribe instances and keep the laptop on AC power.

```powershell
uv run --directory scribe --extra ui python dev/bench_range.py --app $app --models $models --local $local --out $out --devices auto --compare-dispatch --runs 5 --sizes 20 dialogue 1 pause
uv run --directory scribe --extra ui python dev/range_report.py $out
```

Each pair runs fixed first and shared second against the same draft in separate workspaces. The 20-chapter sequence covers cold, warm, overlap and the edit to 215. The dialogue case replaces the body sentences of chapters 201 through 206 in the local draft. Three chapters have distinct requests with cabin numbers. The others repeat a short reply. Each chapter fits in one frame, so fixed dispatch assigns every long chapter to the same worker. The single chapter checks overhead when there is only one frame. Pause interrupts the cold range after the first cache write.

The desktop driver checks the source selection, the exported sentence IDs and text, and the ordered worker results. The report checks the dispatched chapter IDs against the chapters that needed rendering. It also checks CUDA readiness, the two-worker layout with four threads per worker, and the dispatch mode in the job log. Each export must pass the independent packaged validator.

`idle_worker_s` measures unused worker time between the first frame start and the last frame end. Multiply that interval by the configured worker count and subtract the sum of completed frame durations. This includes the time after one worker runs out of work. It excludes model loading and encoding. Warm jobs have no frames. Pause can split a frame across attempts, so the report omits this metric for Pause. `max_boundary_delta_ms` compares every sentence start and end with the first fixed run of the same case.

Apply the [WP3 adoption rule](desktop-ranges.md#adoption-rule) to the full export. Require at least a 10% reduction in median cold time beyond the run-to-run spread and check warm time, memory, sentence timings, validation and Pause separately.
