# Speech reuse across exports

[WP6](https://github.com/Zyxavy/Auloud/issues/56) keeps each desktop export under its range ID. The book's private chapters and sentence audio stay under the source ID. An explicit CLI `--out-dir` still chooses one destination.

## What needs synthesis

A valid private chapter skips assembly. If the chapter needs assembly, Scribe checks the audio for each sanitized clause against the effective voice, speed, pitch and engine version. The first selected chapter to request missing audio owns that request. Other chapters wait for every owner they depend on. Rust receives only missing Kokoro requests. Python handles Piper and can assemble a fully cached chapter without launching a worker.

Cast review compares the resolved voices before and after the proposed change. It counts changed sentences across the draft and checks how many distinct speech requests the affected chapters would need. It estimates time from the uncached character count, 15 characters per audio second and the book's recent rendering rate. This estimate excludes export time. A later build only processes selected chapters.

## Windows checks on 17 December 2026

One [packaged desktop sequence](speech-reuse.jsonl) used the [WP3 synthetic book](desktop-ranges.md) and an RTX 4050. The fixture repeats prose. The counts below measure actual synthesis calls. The times include independent bundle validation and describe one run per case. They cannot establish a speedup.

| Selection | Reused chapters | Synthesis calls | Workers with frames | Export seconds | Peak RAM MiB | Peak VRAM MiB |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 201-220, empty cache | 0 | 22 | 2 | 49.45 | 2462 | 1916 |
| 201-220, unchanged | 20 | 0 | 0 | 12.44 | 231 | 0 |
| 211-230 | 10 | 10 | 2 | 33.83 | 2441 | 1306 |
| 211-230, one sentence edited in 215 | 19 | 1 | 1 | 30.27 | 1176 | 659 |

All four exports passed validation. The driver checked range IDs, source order and consecutive bundle indices. Chapters 211-220 carried over. The files from 201-220 retained their hashes after both later exports. The unchanged job had no worker startup messages, frames or synthesis calls. Its independent validation took 5.07 seconds.

## Preview engine lifetime

Keep the engine scoped to a preview. The [CPU preview experiment](scene-preview.jsonl) rendered five different short lines, each followed by an exact repeat. A second process ran the same sequence with a retained engine. Each new line made one synthesis call. Repeats decoded cached audio with zero calls. Timing covers the scene renderer through WAV creation and excludes HTTP and playback.

| Engine lifetime | New line seconds, median and range | Repeat milliseconds, median and range | Median idle working set after repeat |
| --- | --- | --- | ---: |
| One preview | 7.57 (7.18 to 11.32) | 7.3 (7.0 to 9.8) | 92 MiB |
| Retained in experiment | 3.97 (3.62 to 8.84) | 6.3 (3.5 to 6.6) | 466 MiB |

The retained engine avoided model startup on subsequent new lines. The first line in each process included startup. The two sequences ran in separate blocks, so load and run order could affect the difference. Repeat times overlapped. Retention cost 374 MiB of median idle working set. The experiment verified that no engine remained live after cleanup. Production releases the engine after each preview and reads the current model identity on the next request.

## Reproduce

Use the isolated release layout and GPU overlay from WP3. Choose an unused output directory.

```powershell
uv run --directory scribe --locked --extra ui python dev/bench_range.py --app $app --local $local --models $models --out $out --devices auto --sizes 20 --runs 1
uv run --directory scribe --locked --extra ui python dev/range_report.py $out
uv run --directory scribe --locked --extra ui python dev/bench_preview.py $models
uv run --directory scribe --locked --extra ui python dev/bench_preview.py $models --retain
```
