# Recorded word timing feasibility

Offline alignment recovered word onsets from finished MP3 and AAC in the controlled sample. It covered 111 of 157 sentences from two real chapters, with the other 46 falling back to sentence highlighting. Kokoro phoneme durations covered more of the controlled sample. The two approaches are ready for a broader timing study before a Player feature. The bundle format and Player playback path still carry sentence timings.

## Controlled sample

Rendered two original mini-chapters with alternating `am_onyx` and `af_heart` voices through Scribe's existing chapter assembler. The source covered punctuation, repeated words, contractions, numbers, and expanded titles. Scribe encoded MP3. FFmpeg encoded AAC from the same chapter PCM. Both decoded to within 1 ms of the source WAV duration in this setup.

Marked 23 approximate acoustic starts on the source PCM spectrograms before looking at alignment output. The references favor clear word starts and have visual boundary uncertainty in the tens of milliseconds. A separate render using Kokoro's timed API shifted the sentence windows by at most 2 ms. Timing error below refers to the absolute difference against those acoustic marks. The uniform baseline uses the same 16 labeled words accepted by MP3 alignment.

| Method | Sentences with word timings | Words with timings | Labeled words scored | Median error | p90 error | Worst error |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Equal spacing inside sentence | 9/12 sampled | 53/75 sampled | 16 | 110 ms | 596 ms | 691 ms |
| Wav2Vec2 on final MP3 | 9/12 | 53/75 | 16 | 15 ms | 83 ms | 100 ms |
| Wav2Vec2 on final AAC | 9/12 | 53/75 | 16 | 15 ms | 83 ms | 100 ms |
| Wav2Vec2 on source WAV | 9/12 | 53/75 | 16 | 15 ms | 83 ms | 100 ms |
| Kokoro phoneme durations | 11/12 | 68/75 | 19 | 39 ms | 111 ms | 139 ms |

The recorded-audio prototype decodes each chapter on the PC, uses bundle sentence windows, and compares the greedy Wav2Vec2 transcript to the normalized source text. It emits word starts from the model's 20 ms frame grid on exact normalized agreement. `Mr.` aligned after expansion. `Dr. Reed tapped` produced `DOCTOR REED TAP`, the word `then` was heard as `than`, and `12` was outside the prototype's normalization. All three sentences use sentence highlighting. An initial forced path placed the final repeated `go` 525 ms late even though the greedy transcript agreed. Reading the greedy token frames directly fixed that case across WAV, MP3 and AAC and removed the forced-path code.

The installed `kokoro-v1.0.onnx` exposed `waveform` and `duration`. The installed FP16 export exposed only `waveform`. `create_timed()` returned the phoneme times for its own PCM. Repeating one timed synthesis produced the same phoneme timings but different samples, so collect the durations from the inference that produced the audio. The prototype paired display words to phoneme groups only when counts agreed. A production mapper needs to verify the text correspondence as well. `Dr. Reed` failed the grouping check, and the checked phoneme starts ran a median 39 ms late. This path was measured with the Python engine. The Rust worker and Android TTS engines need their own timing checks.

## Real chapters

Scribe rendered source chapters 2 and 3 of the pinned Standard Ebooks *Pride and Prejudice* with the CA9 cast and Python/Kokoro CUDA path. The range bundle passed `scribe validate`. The four-thread CPU alignment measurements include FFmpeg decoding and exclude model load (0.44–0.53 s). Natural-text results measure fallback coverage. Manual onset accuracy was measured on the controlled sample above.

| Source chapter | Audio | Accepted sentences | Words timed | Decode and analysis |
| --- | ---: | ---: | ---: | ---: |
| 2 | 4:39 | 44/64 | 527/799 | 12.9 s |
| 3 | 9:48 | 67/93 | 1,065/1,708 | 27.8 s |
| Total | 14:27 | 111/157 (70.7%) | 1,592/2,507 (63.5%) | 40.6 s |

## Storage decision

The owner approved the private cache in D-242. See the [import steps](../ui-runbook.md#recorded-word-highlighting). The version 1 timing file carries the SHA-256 hashes of the exact audio and chapter files, the chapter number, and ordered sentence records. Each aligned word has a UTF-16 start, exclusive end, and absolute chapter onset in milliseconds. The PC report retains diagnostics. The separate Player export omits recognized text. Pass `--reference dev/alignment-reference.csv` on the original controlled sample to reproduce the signed onset errors and skipped count.

Player checks the timing schema and both hashes before using a cached chapter. A new recording or an edit requires a fresh import. The Tab A7 showed the same word at 17 seconds in Scroll at 1.5x and Pages at 1.75x after a backward seek. The sample used MP3. AAC decoder priming still needs a device check.

## Reproduce

Use the existing Scribe environment, FFmpeg, and the installed Kokoro v1.0 model. The external study weights are the Apache-2.0 [base Wav2Vec2 model](https://huggingface.co/facebook/wav2vec2-base-960h) exported to [ONNX at revision `a19f851b`](https://huggingface.co/Xenova/wav2vec2-base-960h/tree/a19f851b3d42865797e410752b4c570c871e4825). Place `onnx/model.onnx` and `vocab.json` together in a local directory. The checked `model.onnx` SHA-256 is `e46614273f03ff4b87923a965e417fa72004825522cb007c9c25633b8475490d`. The scripts run locally with the Python environment already used by Scribe.

```powershell
uv run python -m dev.make_alignment_sample <kokoro-model-dir> <scratch-sample>
uv run python -m dev.recorded_word_alignment <alignment-model-dir> <chapter-json> <chapter-audio> --output <report-json>
```

Use each generated `chNNN.json` with the corresponding WAV, MP3 or M4A. The native timings are in `chNNN.native.json`. For the novel run, build the pinned EPUB with `--chapters 2-3 --engine python --device cuda --workers 1 --strict`, using the matching draft and cast from the [speaker evaluation](local-speaker-suggestions-2026-12-09.md), then run the same alignment command on each generated chapter. For visual reference, crop the WAV to the sentence's existing `start_ms` and `end_ms` and use FFmpeg's `showspectrumpic`. These are the approximate manual starts in milliseconds relative to each sentence. Word indexes are zero-based.

| Chapter / SID | Word indexes | Manual starts (ms) |
| --- | --- | --- |
| 1 / 1 | 0, 1, 2, 3 | 80, 420, 1,120, 1,685 |
| 1 / 2 | 0, 2, 3 | 75, 680, 1,380 |
| 1 / 3 | 0, 1, 2, 4, 5 | 50, 510, 850, 1,305, 1,710 |
| 2 / 1 | 0, 1, 2, 3 | 35, 815, 1,420, 1,985 |
| 2 / 2 | 0, 1, 2 | 110, 480, 855 |
| 2 / 3 | 0, 2, 3, 6 | 95, 850, 1,140, 1,705 |
