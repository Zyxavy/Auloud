# Phase 1 measurements on Windows

The [Phase 1 changes](https://github.com/Zyxavy/Auloud/issues/61) reduce Scribe validation time on the golden fixture and Player allocation volume on the JVM. These runs used the same Windows laptop and baseline `203c440`. Other builds and tests ran concurrently. The measurements do not establish full export throughput or Android performance.

## Scribe

Compare `203c440` with `884fb2f` in one Python process. Time `bundle.validate.probe_audio_ffprobe` on `spec/fixtures/scribe-golden/audio/ch001.mp3`, then `bundle.validate.validate_bundle` on the two-chapter fixture. Use the same system ffprobe for both versions. Reverse the order on alternate pairs. Compare every result with the first baseline and require a valid bundle.

All six pairs returned the same metadata and verdicts. The 7.45-second mono MP3 had a 24 kHz sample rate and a constant bitrate of 64 kbps. Combining packet and stream inspection removes one process launch per check. Private and independent checks still run separately.

| Operation | Baseline median and range in ms | Phase 1 median and range in ms |
| --- | ---: | ---: |
| Probe one MP3 | 237.77 (198.54 to 321.72) | 119.82 (101.95 to 159.80) |
| Validate two chapters | 681.79 (649.62 to 900.60) | 365.46 (335.69 to 441.63) |

## Player

Compare the Core debug classes from `203c440` and `11a9cc2` on JDK 17. Feed `ChapterAssembler.assemble` 100 one-sentence paragraphs, alternating 16 kHz and 24 kHz. Reuse one second of sine samples per rate with sample value `sin(i * 0.05)`. Set narrator gain to 1.5 and target peak to 0.8. Use `CollectingEncoderSink`. Check 100 timings, 3,600,000 output samples, 150,000 ms duration and a peak within 0.00001 of the target.

Read the current thread's allocated bytes before and after assembly with `ThreadMXBean`. Use six pairs of fresh JVMs in alternating order. Discard five warmups and measure five assemblies per JVM. All 60 measured assemblies passed the output checks.

| Measurement | Baseline median and range | Phase 1 median and range |
| --- | ---: | ---: |
| Allocated bytes | 36,823,616 (36,823,616 to 36,824,504) | 19,221,216 (19,221,216 to 19,222,104) |
| Elapsed ms | 395 (307 to 552) | 410 (343 to 511) |

The two passes avoid 100 temporary arrays of 16,000 doubles. The read-only peak pass also avoids 50 copies of 24,000 floats. Those sample buffers account for 17,600,000 bytes of the 17,602,400-byte median difference. The timing ranges overlap. The test excludes spool I/O, synthesis, AAC encoding and Android runtime behavior.

## Verification on 17 December 2026

The checked code includes the render-panel fix in `40e8999`. The initial Core run exposed a race between clearing the start request and publishing the failed job. Player now publishes the observed job and the flag in the same state update. The test uses the coroutine scheduler to check the first state after the request clears.

- `./scripts/verify.ps1 scribe` built the wheel. Pytest reported 1,406 passes, two skips and five warnings. The Lessac low Piper pair was missing and Windows denied symlink creation. Ruff lint and formatting passed on both changed Python files.
- `./scripts/verify.ps1 player` passed five driver tests, 1,871 Core tests and 1,900 Full tests. Both release builds, license scans and manifest checks passed. Android lint reported 65 warnings per flavor outside the changed files. The builds used the debug signing key.
- `git diff --check 203c440` passed. Changed Kotlin lines passed indentation and whitespace checks. The project has no configured Kotlin formatter.

No Android device or emulator was connected. Keep device rendering time, memory, screen-off behavior, battery use and UI checks open in [Phase 1](https://github.com/Zyxavy/Auloud/issues/61).
