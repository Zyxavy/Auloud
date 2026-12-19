# P7 reader allocations and PDF memory

[Issue 72](https://github.com/Zyxavy/Auloud/issues/72) targeted highlight updates and original PDF navigation. In the 420 dp pane, a published page fell from 927 by 1,200 pixels (4,449,600 bytes) to 630 by 815 (2,053,800 bytes). The 53.8% saving exceeds the 25% target. The old long-edge cap still applies to large or zoomed pages, so a full-width tablet can see no saving.

Median PDF collections fell from five to one. Peak process PSS fell about 3% with overlapping ranges. The median share of over-budget PDF frames rose from 88.75% to 91.67% and p95 was similar. Fewer published pages also mean fewer frames. These results establish lower bitmap allocation and GC activity in this workload. They do not establish smoother scrolling.

Only the active paragraph reads word timing during drawing. It draws the current lines directly and reuses saved geometry until the layout or marks change. Disposed paragraphs already leave the layout map. Reading ART allocation medians fell about 11% with substantial overlap. The measurements cannot isolate individual allocations. [D-262](../DECISIONS.md#d-262-render-one-pdf-page-at-the-displayed-width) explains why the reader keeps no extra page cache.

## Results

[Raw frame durations and trial counters](player-p7-device.jsonl) are in execution order. Each cell shows the median of five runs with the minimum and maximum in parentheses. The fast reverse sweep publishes fewer obsolete pages, which accounts for part of the reduction in total published bytes.

| PDF workload | Baseline | P7 |
| --- | --- | --- |
| Pages published | 34 (33 to 35) | 25 (25 to 25) |
| Published bitmap MiB | 144.28 (140.03 to 148.52) | 48.97 (48.97 to 48.97) |

### Reading

| Metric | Baseline | P7 |
| --- | --- | --- |
| Frames | 160 (158 to 172) | 159 (156 to 171) |
| Frame p50 (ms) | 14.55 (13.96 to 15.11) | 13.33 (13.11 to 14.54) |
| Frame p95 (ms) | 41.50 (39.61 to 43.97) | 42.59 (41.22 to 48.16) |
| Over-budget frames | 57 (46 to 73) | 50 (47 to 72) |
| Estimated missed refreshes | 81 (69 to 102) | 75 (74 to 96) |
| Lost callbacks | 0 (0 to 0) | 0 (0 to 0) |
| Invalid frames | 0 (0 to 0) | 0 (0 to 0) |
| Peak PSS (KiB) | 92,054 (87,233 to 92,850) | 91,727 (87,145 to 92,078) |
| End PSS (KiB) | 92,054 (87,233 to 92,850) | 91,727 (87,145 to 92,078) |
| Collections | 0 (0 to 0) | 0 (0 to 0) |
| GC time (ms) | 0 (0 to 0) | 0 (0 to 0) |
| Blocking collections | 0 (0 to 0) | 0 (0 to 0) |
| ART bytes allocated | 9,637,888 (6,742,936 to 9,913,240) | 8,586,136 (4,907,928 to 8,736,768) |
| Over budget (%) | 35.62 (29.11 to 42.44) | 31.45 (30.13 to 42.11) |

### PDF navigation

| Metric | Baseline | P7 |
| --- | --- | --- |
| Frames | 78 (76 to 80) | 60 (60 to 61) |
| Frame p50 (ms) | 27.57 (24.65 to 28.70) | 29.56 (27.44 to 30.36) |
| Frame p95 (ms) | 44.58 (42.08 to 59.05) | 44.35 (40.74 to 53.77) |
| Over-budget frames | 71 (66 to 74) | 55 (52 to 59) |
| Estimated missed refreshes | 99 (84 to 102) | 79 (73 to 88) |
| Lost callbacks | 0 (0 to 0) | 0 (0 to 0) |
| Invalid frames | 0 (0 to 0) | 0 (0 to 0) |
| Peak PSS (KiB) | 198,010 (192,985 to 199,475) | 191,922 (191,142 to 197,147) |
| End PSS (KiB) | 144,808 (144,538 to 167,480) | 138,138 (136,028 to 138,470) |
| Collections | 5 (4 to 5) | 1 (1 to 1) |
| GC time (ms) | 284 (210 to 290) | 68 (52 to 81) |
| Blocking collections | 0 (0 to 0) | 0 (0 to 0) |
| ART bytes allocated | 3,194,880 (2,998,272 to 3,227,648) | 2,293,760 (2,277,376 to 2,342,912) |
| Over budget (%) | 88.75 (86.84 to 96.10) | 91.67 (86.67 to 96.72) |

Both interaction runs moved the leftmost highlight pixel from x=24 to x=300. Baseline portrait, zoom and landscape widths were all 927 px. P7 produced 540, 927 and 780 px respectively. Both passed page color and navigation checks.

## Measurement

[P1](player-baseline.md) timed import and reader data readiness. It did not measure drawing. For this comparison, both builds use the same generated book and the actual ChapterContent and OriginalPdfView composables. The baseline is b407d73 with only the benchmark Gradle wiring, activity, tests, internal ChapterContent visibility and onFrame observation hook. The candidate adds the P7 production changes. Both use non-debuggable Core debug builds compiled with ART speed. Neither uses release shrinking.

The Galaxy Tab A7 (SM-T500, Android 12, API 31, 1200 by 2000, 240 dpi) was on AC at 100% with a 30.5 C battery before the series. Each of five pairs alternated which build ran first, starting with baseline. Each run reinstalled both isolated APKs and started fresh instrumentation. Reading preceded PDF navigation in every run.

- The test chapter has 160 paragraphs and a saved mark per paragraph. The driver makes 150 spoken-range updates at 28 ms intervals, advancing the sentence every fifth update. This stresses highlight drawing and follow scrolling without a speech engine.
- The 24 generated PDF pages each have 34 text lines and a page-specific color patch. A 420 dp pane advances through pages 1 to 24 at 145 ms intervals and returns through 23 to 2 at 18 ms intervals. Each published bitmap must have the expected center color and white margin. The run must end on page 2.
- FrameMetrics TOTAL_DURATION uses the display's measured 60 Hz rate for a 16.67 ms budget. Estimated missed refreshes sum ceil(duration / budget) minus one for over-budget frames. These are estimates. Callback drops count lost measurements. Percentiles use nearest rank within each run.
- Process PSS samples at the boundaries and about every 100 ms can miss brief peaks. ART allocation and GC deltas include the harness. Published bytes sum allocationByteCount for displayed pages and exclude discarded renders. This sum measures allocation volume, not retained memory.
- A separate interaction run checks the spoken highlight with PixelCopy, zoom controls, orientation changes, next and previous page, and rapid follow. The host handles rotation in place. This does not cover process recreation, subjective text sharpness or endurance.

## Build identity

SHA-256 for the timed APKs

| APK | Digest |
| --- | --- |
| Baseline | `35e5d4f9ebddcd599cfda9efdd2bd5b574c63f6830fba3233fa46fd9acddcf48` |
| P7 | `8f66b22ab697ab9a80ff66a01c0fefec111d90c35b14f3a4f481d5859d28b577` |
| Shared instrumentation | `5042579f00ad48346ea035b4770e7cbae97748e144575a08e7bc0dd7b83f9bc6` |

The interaction tests used each build's own test APK. All ten timed runs used the P7 test APK. Pilots are excluded.

## Reproduce

Use the P7 revision for the candidate. For the baseline in a separate clean checkout of P7, restore ReaderScreen.kt, OriginalPdfView.kt and PdfPageDocument.kt from b407d73. Make ChapterContent internal again and add the nullable onFrame parameter and callback immediately after setting frame as in the test hook. Retain the benchmark source sets and Gradle settings on both sides.

```powershell
Set-Location player
.\gradlew.bat -PauloudReaderBenchmark :app:assembleCoreDebug :app:assembleCoreDebugAndroidTest --max-workers=3
$pkg = 'app.auloud.player.readerbench'
$runner = "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb -s $serial install -r -t app/build/outputs/apk/core/debug/app-core-debug.apk
adb -s $serial install -r -t app/build/outputs/apk/androidTest/core/debug/app-core-debug-androidTest.apk
adb -s $serial shell cmd package compile -m speed -f $pkg
adb -s $serial shell cmd package compile -m speed -f "$pkg.test"
adb -s $serial shell am instrument -w -e class app.auloud.player.reader.ReaderInteractionTest $runner
adb -s $serial shell am instrument -w -e class app.auloud.player.reader.ReaderPerformanceTest $runner
```

Set the approved device serial explicitly and confirm both package names are unused before the first install. Run the interaction class once per build before timing. Repeat the install, compile and performance steps in AB, BA, AB, BA, AB order. Save the P7_RESULT JSON from each successful invocation. Remove only the two isolated packages, test first.

```powershell
adb -s $serial uninstall "$pkg.test"
adb -s $serial uninstall $pkg
Set-Location ..
.\scripts\verify.ps1 player
git diff --check
Set-Location player
$dll = (Resolve-Path build/host-audio).Path
.\gradlew.bat "-PauloudHostAudio=$dll" :app:testCoreDebugUnitTest --tests '*NativeSentenceTest' :app:testFullDebugUnitTest --tests '*NativeSentenceTest'
```

## Verification record

The first host build failed because PdfDocument did not support the chosen use extension. The host now closes it in finally. The initial accessibility lookup missed the nested zoom label. Walking to its clickable parent fixed the check. Both interaction classes passed two tests per build. All ten timed invocations passed. The two isolated packages were removed and the production package remained installed.

The Player verification script passed 19 Python tests, 1,931 Core and 1,971 Full JVM tests with the local P5 reference ZIPs available. Three JNI cases per flavor skipped by default and all six passed in the host library run. Lint reported zero errors and 65 warnings per flavor. Both release builds used the debug signing fallback. All four license scans and both manifest checks passed. The general UI smoke suite requires a dedicated emulator and was skipped. Formatting was checked with git diff --check.
