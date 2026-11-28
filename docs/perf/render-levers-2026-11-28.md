# Kokoro render levers on the RTX 4050 (probe, 2026-11-28)

Throwaway probe: `scribe/dev/probe_render_levers.py`. Nothing in production code changed. Single run per case.

## Machine

- GPU: NVIDIA GeForce RTX 4050 Laptop GPU, 6141 MiB VRAM, driver 576.88, CUDA 12.9 (from nvidia-smi)
- onnxruntime 1.29.0 (CUDAExecutionProvider active in every case), kokoro-onnx 0.6.1
- Models: `kokoro-v1.0.onnx` (fp32, from models/), `kokoro-v1.0-fp16.onnx` (onnx-community/Kokoro-82M-v1.0-ONNX, onnx/model_fp16.onnx, 163 MB, gitignored)

## Workload

40 consecutive sentences (20+ characters) from chapter 97 on, Reverend Insanity work dir, 2689 characters, 174.8 s of audio. Voice am_onyx (narrator in cast.yaml), speed 1.0. Each session warmed with 2 untimed sentences. Each case runs in its own process, so VRAM peaks are per case.

## Case table

| Case | Sessions x threads | Wall s | Sent/s | RTF | Mean ms | p95 ms | Peak VRAM MB | GPU util % |
|---|---|---|---|---|---|---|---|---|
| A1 | 1 x 1 | 25.1 | 1.59 | 6.96 | 628 | 1278 | 1195 | 18.8 |
| A8 | 1 x 8 | 14.7 | 2.72 | 11.88 | 2748 | 5681 | 2559 | 33.6 |
| B2 | 2 x (4+4) | 15.4 | 2.60 | 11.34 | 2862 | 6644 | 4649 | 29.7 |
| B3 | 3 x (3+3+2) | not run | | | | | | |
| D1 | fp16, 1 x 1 | 36.9 | 1.08 | 0.04 (invalid) | 922 | 1143 | 631 | 11.6 |
| D8 | fp16, 1 x 8 | 9.0 | 4.43 | 0.14 (invalid) | 1719 | 2067 | 2309 | 25.1 |

- B3 skipped by rule: projected VRAM 8103 MB (B2 peak + (B2 peak - A1 peak)) > 5500 MB. The projection is a rough estimate, not measured.
- D1 and D8 audio is empty or NaN (see fp16 below), so their RTF and audio timings are not usable.

## Diagnostic (case C, 1 session, 1 thread, fp32)

- Same sentence five times: first run 205 ms, mean of runs 2-5 248 ms.
- "Yes." ten times: mean 90 ms, min 48 ms, first call 287 ms.

## fp16 quality

Not measurable on CUDA. The fp16 model returns a NaN waveform on CUDA. Across the 40 sentences, 39 came back empty (NaN, trimmed to length 0); the one non-empty result had length ratio 0.91 and Pearson 0.84 against fp32. Mean duration ratio over all 40 is 0.02, which is not meaningful.

Spot check on CPU (one sentence, "Chapter 97: Devils run amuck."): fp16 produces 70656 samples with no NaN, fp32 produces 75216 (ratio 0.94). The fp16 weights are valid; the failure is specific to the CUDA execution provider. No CPU fp16 quality run was done.

The WAV folder `C:\Users\kelps\AppData\Local\Temp\auloud_fp16_probe_izbxjcwh` holds the three lowest-correlation pairs, but the fp16 side of each pair is empty. It is not usable for a listening check.

Driver output and per-case JSON: `C:\Users\kelps\AppData\Local\Temp\auloud_render_levers_9n0l0upx\`.

## What the numbers say

1. One session with 8 threads gave 1.71x the sentences/s of one thread (1.59 to 2.72), with p95 latency 4.4x higher (1278 to 5681 ms).
2. Splitting 8 threads across 2 sessions (4+4) gave no gain over one session (2.60 vs 2.72 sent/s) and raised peak VRAM from 2559 to 4649 MB.
3. GPU utilization averaged 19-34% in the fp32 cases (nvidia-smi sampled every ~0.5 s).
4. A one-word call ("Yes.") averaged 90 ms on this stack, not the 0.67 s fixed cost quoted in the brief. The brief's figure did not reproduce in this run.
5. The onnx-community fp16 model returns NaN audio on onnxruntime 1.29.0 CUDA for 39 of 40 sentences; its CUDA timings are not usable.

Model I/O note: the local fp32 `kokoro-v1.0.onnx` has a `duration` output (int64); the fp16 model has none. The brief said the model has no durations output, which holds only for fp16.
