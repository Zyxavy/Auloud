# Speech review before export

[WP7](https://github.com/Zyxavy/Auloud/issues/57) checks each sentence during assembly, including cache hits. The first build after the upgrade reassembles selected chapters to collect findings. Subsequent builds reuse the private chapter and its findings.

In **Make audio**, listen to the flagged sentence and choose **Accept take** or **Retry sentence**. A known synthesis failure has a silent placeholder and an explicit **Accept silence** action. Resume the paused job in **Jobs**. The previous export stays available until the new selection clears review. CLI users can request the same hold with `--review-speech`. The private `speech-review.json` records the selection's findings. Strict builds still abort on synthesis errors.

A retry splits near the middle at a clause boundary or between words. An indivisible word stays whole. The replacement has its own cache and keeps the source sentence ID. Reassembly regenerates timings. If the replacement still triggers a warning, listen again and accept it or change the source or voice. Resume never queues another alternate take.

## What the checks can tell you

The detector inspects 20 ms frames before chapter pauses and loudness adjustment. It checks near-silence, clipping, duration relative to text and speed, interior gaps and large sustained changes in level. At normal speed an interior gap triggers at 1.2 seconds, or 1.8 seconds around text with ellipses or dashes. The level check compares 360 ms windows of active speech after trimming the edges and flags a difference of at least 15 dB. Short clips can have too little speech for this check. Sentence timings alone cannot establish repeated or omitted words.

On 17 December 2026 the deterministic synthetic test set produced **0 false alarms in 12 clean examples** and **12 detections in 12 defective examples** (two per reason). Cases include quiet dialogue, interjections, deliberate breaks, truncated speech, clipping and silence. The 23 distinct cached Kokoro clips checked from the [WP6 fixture](speech-reuse.md) produced no warnings. The fixture repeats prose and has no independent quality labels. These results do not estimate accuracy on full books.

## Chapter 207 repair on Windows

Run from the repository root with a populated WP6 workspace and an unused destination.

```powershell
uv run --directory scribe --locked --extra ui python dev/bench_speech.py C:\bench\wp6\1-auto-20 C:\bench\wp7
```

The benchmark copies the draft and cache, then substitutes one second of silence for the title of chapter 207. The CPU run checked 520 sentences across chapters 201-220 with no synthesis calls before review. Inspection spans summed to **1.94 seconds** (3.7 ms per sentence). Wall time to the review hold was **24.69 seconds**, including assembly, encoding and validation. The summed spans measure detector work and do not establish the increase in wall time.

The only finding was chapter 207, sentence 1. No bundle was published before review. Retry synthesized two parts and changed only `ch207.json` and `ch207.mp3` in the private render. The other 19 chapters retained their hashes. The final bundle passed validation in source order and the trace contained no chapters outside 201-220.
