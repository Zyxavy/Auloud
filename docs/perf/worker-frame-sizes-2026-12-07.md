# Worker frame sizes on the RTX 4050

The Rust orchestrator keeps its 32-sentence worker frames. None of the alternatives reached the required 10% reduction in median cold-cache time.

## Setup

The benchmark used the existing release `scribe-orchestrator.exe` through the same Python launcher as Scribe. It ran 107 self-written sentences in two chapters, with varied lengths, speeds and Kokoro voices. Each cold run had an empty sentence cache. Its warm run used the same cache and a fresh worker process. CUDA used two workers with four synthesis threads each. Frame order was shuffled with a fixed seed over three repeats. The executable SHA-256 starts with `4f88fb0cc0de7e63`. The model and voices hashes start with `beb0d1848dee9a49` and `bca610b8308e8d99`.

Set `SCRIBE_ORCHESTRATOR` to the release binary, then run from `scribe/` with your models and output paths.

```powershell
uv run python -m dev.bench_worker_batches --models <models> --output <fresh-cuda-dir> --device cuda --pause-resume
uv run python -m dev.bench_worker_batches --models <models> --output <fresh-cpu-dir> --device cpu --workers 1 --repeats 1
```

The report records the executable hash and per-sentence cache keys, durations and decoded PCM hashes. Wall time includes starting and stopping the workers. RTF is audio seconds divided by wall seconds. GPU memory is the total use sampled on the first GPU. The benchmark exercises the worker cache stage of the source CLI.

## CUDA measurements

| Frame size | Median cold wall time | Median warm wall time | Median cold RTF | Peak GPU memory | Sampled worker RAM |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 8 | 20.777 s | 3.283 s | 17.951 | 4,672 MiB | 2,444.5 MiB |
| 16 | 18.763 s | 3.296 s | 19.882 | 4,674 MiB | 2,426.3 MiB |
| 32 | 18.663 s | 3.469 s | 19.993 | 4,670 MiB | 2,385.5 MiB |
| 64 | 19.302 s | 3.323 s | 19.324 | 4,674 MiB | 2,390.8 MiB |

Worker RAM is the maximum sampled aggregate working set in the third round. All CUDA warm runs reused all 107 sentence cache entries and decoded exactly the same PCM as their corresponding cold run. Chapter order, sentence order and cache identity matched across frame sizes. Repeated fresh renders at size 32 also produced different PCM hashes and some different sentence durations. Render equivalence therefore needs a tolerance beyond exact hashes if a later candidate passes the performance gate.

## CUDA pause and resume

| Frame size | Time from cancellation request to worker exit | Sentences reused on resume |
| ---: | ---: | ---: |
| 8 | 60 ms | 14 |
| 16 | 46 ms | 30 |
| 32 | 53 ms | 63 |
| 64 | 45 ms | 66 |

The harness requests a stop when the first partial progress event arrives. The four runs reached that event in about 6 to 13 seconds. Each resumed run processed the remaining sentences and validated the resulting order and cached audio.

## CPU fallback spot check

One worker with four threads ran each size once. No GPU memory use was recorded. The size 16 run was restarted in an empty directory after the original session ended, so the CPU numbers are a fallback smoke test.

| Frame size | Cold wall time | Warm wall time | Cold RTF |
| ---: | ---: | ---: | ---: |
| 8 | 55.495 s | 2.840 s | 6.723 |
| 16 | 103.101 s | 3.075 s | 3.620 |
| 32 | 53.545 s | 2.176 s | 6.968 |
| 64 | 52.983 s | 2.590 s | 7.042 |

All four CPU warm runs reused all 107 cached sentences. Across CUDA and CPU, 20 completed result files were rechecked for chapter and sentence order, cache validity, non-silent decoded audio and durations that match the sample counts. The unchanged 32-frame setting remains the production decision.
