# Private chapters during synthesis

[WP5](https://github.com/Zyxavy/Auloud/issues/55) makes the first selected chapter available for private preview sooner. Chapter 201 validated before synthesis finished in all five overlapping runs. The median lead was 4.08 seconds. In the sequential runs it validated a median 3.60 seconds after synthesis ended.

## Windows results, 17 December 2026

The [ten cold exports](chapter-pipeline.jsonl) used the [WP3 desktop fixture](desktop-ranges.md) on the RTX 4050 laptop. Each pair started with a sequential render, followed by an overlapping render in a separate workspace. Both used the same release helper, GPU overlay, fixed dispatch, two workers and four threads per worker. Each export covered 520 sentences in chapters 201 through 220. Repeated prose reduced synthesis to 30 cache misses per run. These medians describe this fixture.

| Measure | Sequential | Overlap |
| --- | ---: | ---: |
| First chapter validated, any source (s) | 10.68 | 8.81 |
| Chapter 201 validated (s) | 13.00 | 8.85 |
| Export through independent validation (s) | 31.64 | 30.57 |
| Peak process tree RAM (MiB) | 3108 | 3241 |
| Peak device VRAM (MiB) | 5357 | 5357 |
| Time with a synthesis call running (s) | 3.97 | 4.35 |
| Time with an encoder running (s) | 6.07 | 6.66 |

Chapter 201 took 12.56 to 13.42 seconds sequentially and 8.57 to 8.97 seconds with overlap. The median fell by 32%. Overlap keeps workers resident while encoders run and costs 133 MiB more median peak RAM. Export times ranged from 28.28 to 32.31 seconds sequentially and 29.56 to 32.26 seconds with overlap. The 3.4% median reduction falls within this spread and below the [WP3 throughput threshold](desktop-ranges.md#adoption-rule). The reason to enable overlap is earlier private preview.

All ten exports passed independent validation. The driver checked text, sentence IDs, worker results and source order. Maximum paired sentence boundary differences were 22, 22, 741, 43 and 22 ms. The third sequential run differed from the first sequential run by up to 719 ms. Every overlapping run stayed within 22 ms of that first baseline. Fresh synthesis varied, so these runs cannot establish sample equivalence or attribute the outlier to scheduling.

After timing stopped, the driver decoded each MP3 to floating-point PCM with bundled FFmpeg. The largest absolute paired differences were 0.223 to 0.369 dB for chapter peak and 0.288 to 0.501 dB for chapter RMS. Sequential reruns differed from the first baseline by up to 0.355 dB peak and 0.692 dB RMS. A separate pass over all 200 MP3s with FFmpeg's `ebur128=framelog=verbose` filter measured integrated loudness. The largest absolute differences per pair were 0.5, 0.5, 0.3, 0.3 and 0.4 LU. Sequential repeats varied by up to 0.7 LU from the first baseline.

A separate desktop check used `--devices auto --runs 1 --sizes 1 pause` in a fresh output directory. A cold single chapter used one worker and its cached rerun used none. Both exports and the paused then resumed range passed validation.

## Handoff and recovery

With `--chapter-ready`, Rust emits one `chapter_ready` event per source chapter after validating all its batches. An empty chapter needs no batch. Python acknowledges with `ok\n` after it admits the work. While Python waits for space, Rust stops accepting batch completions. Each worker can hold one outstanding batch. Assembly has one slot per render thread and encoding has two slots. Fully reusable chapters bypass Rust. A single frame starts at most one worker.

Python checks the private audio and timed text before committing the pair. It reports completion once and drains finished encodes even when Rust is quiet. On automatic fallback, Python submits only chapters still awaiting admission. Resume rechecks committed pairs. A stopped build leaves the previous export in place. The final bundle uses selection order and retains the source indices and range ID.

## Reproduce

Use the isolated Windows layout from [WP3](desktop-ranges.md) and an unused output directory. Set `SCRIBE_PIPELINE=sequential` for a manual baseline. The comparison sets both modes itself.

```powershell
uv run --directory scribe --locked --extra ui python dev/bench_range.py --app $app --models $models --local $local --out $out --compare-pipeline --runs 5
uv run --directory scribe --locked --extra ui python dev/range_report.py $out
```

The report records the first validation of any chapter in `first_s` and source 201 in `first_selected_s`. Positive `synthesis_after_first_s` means the final synthesis call ended after 201 validated. The `peak_rms_dbfs` pairs follow source order. Boundary deltas in the report use the first sequential run as reference. To compare pairs, subtract corresponding `boundaries_ms` values in adjacent local cold results.
