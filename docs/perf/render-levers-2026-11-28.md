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

## RT5 spike: multi-sentence calls (probe, 2026-11-28)

Probe: `scribe/dev/probe_batch_sentences.py`. Same 40 sentences as above (work dir `scribe/.scribe/d87f326b-...`, read only), voice am_onyx, speed 1.0, fp32, CUDA, 2 untimed warm-up sentences, one child process per case.
R = today's per-sentence `engine.synth`. G<k> = up to k consecutive sentences per `_infer` call (token cap 500). Each sentence is cut at the model's phoneme edges, then trimmed and given pauses the way `Kokoro.create_timed` does for one sentence. Quality is compared with R_t1 (reference 174.6 s of audio).

| Case | Sentences per call | Infer calls | Wall s | Sent/s | ms per call mean / p95 | Wall ms per token | GPU % | Peak VRAM MB |
|---|---|---|---|---|---|---|---|---|
| R_t1 | 1 | 40 | 21.5 | 1.86 | 538 / 1081 | 7.6 | 18.8 | 1195 |
| R_t8 | 1 | 40 | 14.0 | 2.86 | 2592 / 5923 | 4.9 | 27.6 | 2559 |
| G2_t1 | 2 | 20 | 29.7 | 1.35 | 1484 / 2966 | 10.4 | 19.8 | 1203 |
| G2_t8 | 2 | 20 | 22.0 | 1.82 | 7593 / 12082 | 7.7 | 24.3 | 2541 |
| G4_t1 | 4 | 10 | 43.2 | 0.93 | 4322 / 7245 | 15.1 | 21.9 | 2219 |
| G4_t8 | 4 | 10 | 37.5 | 1.07 | 22080 / 33176 | 13.1 | 22.6 | 2465 |
| G8_t1 | 5 to 8 | 7 | 57.2 | 0.70 | 8168 / 11108 | 19.9 | 27.8 | 2217 |
| G8_t8 | 5 to 8 | 7 | 52.6 | 0.76 | 41268 / 52338 | 18.3 | 25.9 | 2385 |

| Case | Duration ratio mean (min-max) | Outside 0.85-1.15 | Envelope corr mean / median / min | Cut-edge RMS mean (max) | Total audio s (ratio) |
|---|---|---|---|---|---|
| R_t8 (noise floor) | 1.000 (0.980-1.017) | 0 | 0.985 / 1.000 / 0.729 | 0.0001 (0.0004) | 174.7 (1.000) |
| G2_t1 | 0.929 (0.668-1.138) | 1 | 0.511 / 0.488 / -0.035 | 0.023 (0.152) | 163.1 (0.934) |
| G4_t1 | 0.866 (0.669-1.003) | 14 | 0.293 / 0.291 / -0.153 | 0.029 (0.101) | 152.2 (0.871) |
| G8_t1 | 0.797 (0.658-0.933) | 32 | 0.221 / 0.224 / -0.082 | 0.026 (0.106) | 140.5 (0.804) |

The _t8 grouped rows match their _t1 rows within 1 to 3 percent. The R reference edge RMS is 0.0001 mean, 0.0003 max. No sentence was empty or under half its R length in any case.

Facts:
1. Grouping lowered throughput at both thread counts. Cost per token rises with call length: 538 ms for 71 tokens (R) against 8168 ms for 410 tokens (G8), so fewer calls save no time.
2. Grouped audio is a different rendering, not a cut of the same audio. A joined call of the first two sentences (indices 0 and 1) gives 200 duration frames, against 270 when run alone. Giving the call the style row for the first sentence's length gives 188 frames, so most of the change comes from the model's context response.
3. Total spoken length falls with group size: 6.6% shorter for G2, 12.9% for G4, 19.6% for G8.
4. Joined audio runs on through sentence boundaries, so every cut lands mid-speech (cut-edge RMS about 0.025 against 0.0001). A control with one sentence through the same code (G1) matches R's edges and length, so the cut mapping is right and the seam energy comes from the join.
5. The R path is not bit-identical from run to run: one sentence rendered twice in one process gave 69808 and 70528 samples. The R_t8 vs R_t1 gap is therefore run-to-run noise (envelope corr min 0.73), and the probe's "identical audio = False" line reports noise, not a thread race.

WAV pairs (R_t1 then G8_t1): `C:\Users\kelps\AppData\Local\Temp\auloud_batch_wav_o5j4knj0` (sentences 4, 2, 14 worst by envelope corr; 10, 39, 6 random).

## Spike: processes vs threads (probe, 2026-11-28)

Probe: `scribe/dev/probe_proc_vs_thread.py`. Same 40 sentences through per-sentence `engine.synth`, fp32, CUDA, one run per config. P2T4 = 2 spawned processes, each with 1 session and 4 threads, 20 sentences each. Workers warm up, then start together on a barrier. Aggregate = 40 / (latest finish - earliest start).

| Config | Processes x threads | Sent/s | Window s | GPU % | Peak total VRAM MB | Per-process sent/s |
|---|---|---|---|---|---|---|
| P1T8 | 1 x 8 | 2.94 | 13.6 | 36.9 | 2561 | 2.94 |
| P2T4 | 2 x 4 | 4.43 | 9.0 | 85.5 | 4728 | 2.48 and 2.22 |
| P4T2 | 4 x 2 | not run | | | | P2T4 peak 4728 MB is over the 4500 MB gate |

P2T4 / P1T8 = 1.51.

Facts:
1. Two processes gave 1.51x the sentences/s of one process with 8 threads (4.43 against 2.94). The two worker windows overlapped (0 to 8.1 s and 0 to 9.0 s).
2. GPU utilization was 85.5% with two processes against 36.9% with one, so the device had headroom at one process.
3. Peak VRAM was 4728 MB with two processes against 2561 MB with one, so P4T2 was skipped by the 4.5 GB gate.
4. Two sessions in one process gave no gain (D-215 case B2, 2.60 sent/s), so the gain appears to need separate processes. The P1T8 baseline (2.94) matches D-215 A8 (2.72) within about 8%.
5. Rule, stated before the run: if P2T4 is over 1.3x P1T8, in-process contention (GIL or host) is the limiter; if within 10%, the device or driver is. The result is 1.51x, so the rule points to in-process contention. One run per config.
