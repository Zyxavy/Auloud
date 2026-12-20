# P10. When can Player trust chapter one?

[Issue 75](https://github.com/Zyxavy/Auloud/issues/75) evaluates chapter discovery, sentence segmentation and PDF text extraction separately. The experiments build on `da6f031` on `perf/player-performance`. The production importer still publishes chapter one with a complete manifest.

## Which costs matter for opening a book?

[P1](player-baseline.md) established the generated workloads. [P2](player-p2.md) repeated them with paired builds in fresh processes. Use the P2 pairs for comparison because P1 grouped several trials in one process.

| P2 workload | First publication, ms | Complete import, ms | Peak PSS, KiB |
| --- | ---: | ---: | ---: |
| 100 PDF pages | 2,526 (2,493 to 2,537) | 2,783 (2,744 to 2,859) | 84,300 (77,865 to 86,920) |
| 100 EPUB chapters | 658 (656 to 686) | 1,258 (1,243 to 1,341) | 70,697 (70,335 to 71,009) |

PDF ranked first for both delay and sampled memory on these books. P2 deferred sentence splitting and dialogue tagging for later chapters. Both formats still read the whole source to determine the final chapter list. The first question is how early the importer can determine chapter one without changing its contents later.

The other trials measure different parts of Player. [P3](player-p3.md), [P4](player-p4.md) and [P5](player-p5.md) cover voice throughput, playback gaps and model selection. [P6](player-p6.md) measures speech reuse and [P8](player-p8.md) covers assembly and screen-off playback. Those costs occur after text is available. [P7](player-p7.md) measured PDF bitmap drawing, which uses a different API from text extraction. [P9](player-p9.md) established the package size and encrypted PDF checks for evaluating another parser.

## Decision criteria

- Compare the same generated source on each side. Warm both implementations, alternate order over five pairs and retain the ranges. Treat changes within run-to-run variation as inconclusive.
- Require identical chapters, titles, IDs, text, page references, sentence roles and warnings. A stable chapter in memory still needs a safe publication and recovery path before readers can use it.
- Reject a shared segmenter that changes existing sentence boundaries. Compare the UTF-8 and UTF-16 interfaces separately to catch offset conversion errors.
- Compare PDF text after Player's paragraph normalization as well as raw page text. Check ordinary, owner-encrypted and password-protected documents. Consider the cost of both ARM libraries and the API 24 requirement before changing the parser.

## Kotlin discovery on the Galaxy Tab A7

On the 100-unit books, lazy discovery produced the same first chapter earlier in all five pairs. Median time to that callback fell by 286.8 ms for EPUB and 1,421.0 ms for PDF. Instrumentation confirmed that EPUB read two of 100 spine entries and PDF read pages 1 to 20 before the callback. A 20-page PDF has only one range, and its result was inconclusive. Full discovery ranges overlap on every workload.

[Raw measurements](player-p10-discovery.jsonl) cover five alternating pairs after a warmup pair on the SM-T500, Android 12 (API 31), plugged in at 100% with battery temperature 30 C and thermal status 0. EPUB counts chapters and PDF counts pages. Each cell gives the median and range. Split and tag columns cover all chapters after discovery. Three 20-chapter EPUB trials had no in-flight memory sample.

| Book | Method | First chapter ms | Full discovery ms | Split ms | Tag ms | Sampled peak PSS MiB |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| EPUB 20 | eager | 105.2 (99.9 to 131.5) | 105.2 (99.9 to 131.5) | 24.1 (20.9 to 25.4) | 30.3 (24.8 to 32.1) | 37.0 (28.5 to 67.4) |
| EPUB 20 | lazy | 21.6 (16.8 to 26.9) | 108.7 (96.6 to 118.0) | 22.7 (20.8 to 27.1) | 29.5 (25.9 to 29.7) | 52.2 (27.1 to 80.0) |
| EPUB 100 | eager | 314.8 (300.4 to 374.4) | 314.8 (300.5 to 374.4) | 99.6 (97.3 to 104.4) | 114.4 (112.8 to 118.7) | 36.7 (33.1 to 39.2) |
| EPUB 100 | lazy | 28.0 (26.9 to 40.3) | 313.5 (289.3 to 350.4) | 97.3 (94.5 to 102.5) | 113.4 (108.9 to 120.9) | 36.1 (33.0 to 36.6) |
| PDF 20 | eager | 411.9 (391.8 to 485.6) | 412.4 (392.3 to 486.1) | 21.3 (21.0 to 22.7) | 24.1 (23.6 to 32.4) | 36.3 (34.1 to 38.5) |
| PDF 20 | lazy | 403.0 (372.3 to 471.8) | 403.7 (373.1 to 472.4) | 25.1 (21.3 to 27.0) | 24.1 (23.7 to 30.7) | 41.6 (36.8 to 42.6) |
| PDF 100 | eager | 1,810.4 (1,745.3 to 1,839.4) | 1,811.0 (1,746.0 to 1,840.1) | 106.7 (103.1 to 108.4) | 119.4 (110.1 to 125.7) | 42.5 (41.3 to 45.2) |
| PDF 100 | lazy | 389.4 (383.5 to 403.4) | 1,767.6 (1,750.7 to 1,814.9) | 107.3 (105.9 to 112.6) | 107.8 (106.6 to 113.2) | 42.0 (39.6 to 47.0) |

All 12 EPUB and five PDF edge tests passed, including cancellation and retry. The paired test checked complete structures, sentence IDs, roles, page coverage and warnings. Keep the prototype out of the publication path. The library needs the final chapter list to support navigation and resume. A follow-up should test opening a read-only first chapter while import continues, including a later read failure, before promising a faster time to reading. The trials do not show a consistent memory saving.

## Shared sentence boundaries

The [first Android runs](player-p10-rust-initial.jsonl) found the same four differences in 78 cases on ARM64 and ARMv7. Neither process ran timed pairs. Rust merged sentences where Player split before `Paris` in `e.g. Paris`, `John` in `i.e. John`, `2020` in `1. 2020 ENDED.` and `12` in `No. 12.`.

The revised Rust rules allow a break after `e.g.` or `i.e.` before a capital. After a period and space, Rust looks past digits for a lowercase continuation. It keeps `No. 12 dollars.` together but splits `No. 12.` into two sentences.

In the [final Android runs](player-p10-rust.jsonl), Rust matched Player on all 78 cases in both Tab A7 processes. After warmup, the test alternated order over five pairs per process. Each side split 175 paragraphs five times, producing 3,520 sentences with identical boundary checksums. Times include sentence construction and the Rust JNI calls. Cells show median elapsed time and range.

| Process | Kotlin ms | Rust ms |
| --- | ---: | ---: |
| ARM64 | 175.7 (167.8 to 187.4) | 12.1 (11.8 to 12.7) |
| ARMv7 | 200.3 (194.6 to 221.9) | 12.9 (12.5 to 14.0) |

Rust was faster in every pair. The test excludes discovery, dialogue tagging and publication, so it cannot predict the time to open a book. ART allocation counters exclude native allocations and cannot establish total memory savings.

The [host comparison](player-p10-scribe-rust.json) covers 15 paragraphs from the shared ingest fixtures and 27 from the dialogue cases. Both Rust interfaces returned the same UTF-16 offsets on all 42 paragraphs. All text round-tripped. Scribe and Rust agreed on 40.

| Dialogue case | Scribe UTF-16 boundaries | Rust UTF-16 boundaries |
| --- | --- | --- |
| `mixed-spacing-roundtrip` | 0, 27, 36 | 0, 10, 27, 36 |
| `leading-trailing-space-roundtrip` | 0, 44 | 0, 33, 44 |

In both cases two spaces follow a closing quote. Scribe's pySBD 0.3.4 keeps the next phrase in the same sentence. Rust splits it off, which changes the sentence count and can shift later sentence IDs. Keep the existing segmenters. Resolving the difference requires choosing the intended behavior across both readers before migrating either one.

Run `scribe\.venv\Scripts\python.exe player/tools/p10/compare_scribe.py` from the repository root. Exit 2 reports valid output with different boundaries. Exit 1 indicates invalid output or a failed run. Exact parity returns 0.

## PDF text extraction

PDFium finished extraction sooner in all 20 pairs. On the 100-page input, median complete extraction took 290.7 ms versus 1,768.2 ms in the 64-bit process and 575.9 ms versus 2,270.5 ms in the 32-bit process. These are separate parser trials. Do not add these differences to the discovery savings above or extrapolate them to full import. Both processes ran on the same Tab A7. The 32-bit process does not reproduce the Tab E's hardware.

[Raw PDF results](player-p10-pdfium.jsonl) contain all measured pairs and fixture verdicts. The first range contains 20 pages. Cells show medians and ranges over five alternating pairs after a warmup. The 25 ms sampling interval can miss peaks. PSS includes shared process state and retained output from earlier runs.

| Process bits | Pages | Parser | First range ms | Complete ms | Sampled peak PSS MiB |
| ---: | ---: | --- | ---: | ---: | ---: |
| 64 | 20 | PDFBox | 418.7 (414.4 to 573.3) | 419.3 (414.8 to 573.8) | 34.0 (31.8 to 42.1) |
| 64 | 20 | PDFium | 101.7 (93.8 to 105.8) | 102.5 (94.6 to 106.6) | 26.7 (24.4 to 37.9) |
| 64 | 100 | PDFBox | 413.6 (384.9 to 416.8) | 1,768.2 (1,661.2 to 1,862.8) | 44.5 (39.1 to 49.4) |
| 64 | 100 | PDFium | 102.8 (101.7 to 105.5) | 290.7 (288.6 to 292.6) | 39.2 (33.8 to 43.0) |
| 32 | 20 | PDFBox | 568.7 (493.8 to 777.0) | 569.2 (494.3 to 780.8) | 64.1 (58.3 to 71.5) |
| 32 | 20 | PDFium | 209.2 (132.6 to 251.2) | 210.2 (133.6 to 259.8) | 55.8 (54.3 to 59.1) |
| 32 | 100 | PDFBox | 538.5 (434.2 to 581.9) | 2,270.5 (2,014.5 to 2,460.1) | 70.9 (68.3 to 75.0) |
| 32 | 100 | PDFium | 194.2 (167.4 to 208.1) | 575.9 (459.3 to 662.1) | 66.5 (59.4 to 68.7) |

The two parsers returned identical paragraphs after Player normalization for all generated pages and all three readable fixtures. Raw text differed on generated pages and the shared PDF golden fixture. The previews show LF versus CRLF line endings. Both parsers read the owner-encrypted and plain PDFs and refused the password-required PDF with the expected password error.

**Keep PDFBox in production.** PDFium merits a wider trial on multi-column text, unusual fonts, real page breaks and malformed files. The benchmark approval covers synthetic and repository inputs only. Before considering distribution, verify the native binary's upstream revision and notices and assess the size of a release build that replaces PDFBox. The trial APK includes both engines.

## Package cost

[APK inventory and SHA-256 hashes](player-p10-apks.json) cover six isolated Core debug builds and their instrumentation APKs, plus the two initial Rust builds. The table uses host APK bytes and the revised Rust libraries. The ARM32 build uses the existing Tab E flag, so compare each candidate with its own baseline.

| Host ABI set | Baseline | With Rust | Rust increase | With PDFium | PDFium increase |
| --- | ---: | ---: | ---: | ---: | ---: |
| ARM64 and ARMv7 | 16,341,064 | 16,930,642 | 589,578 | 24,957,666 | 8,616,602 |
| ARMv7 | 16,359,071 | 16,604,615 | 245,544 | 19,814,735 | 3,455,664 |

## Reproduce on Android

Use a dedicated device with the two `.performance` packages absent. Build from `player/` and save the APKs before changing flags. Gradle reuses the same output paths.

```powershell
$flags = @("-PauloudPerformanceBenchmark")
# For PDFium only, append "-PauloudPdfiumBenchmark" to $flags.
# For ARMv7 only, append "-PauloudTabE" to $flags.
.\gradlew.bat @flags :app:assembleCoreDebug :app:assembleCoreDebugAndroidTest
$app = "app/build/outputs/apk/core/debug/app-core-debug.apk"
$test = "app/build/outputs/apk/androidTest/core/debug/app-core-debug-androidTest.apk"
$pkg = "app.auloud.player.performance"
$runner = "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb -s $serial install -t $app
adb -s $serial install -t $test
```

For the Kotlin baseline, run the following classes separately. Capture raw instrumentation output with `-r` so the measurement fields survive.

```powershell
adb -s $serial shell am instrument -w -r -e class app.auloud.player.ingest.LazyEpubTest $runner
adb -s $serial shell am instrument -w -r -e class app.auloud.player.ingest.LazyPdfTest $runner
adb -s $serial shell am instrument -w -r -e class app.auloud.player.ingest.DiscoveryBenchmarkTest $runner |
    Set-Content -Encoding utf8 discovery.txt
uv run --no-project --python 3.13 python tools/discovery_report.py discovery.txt --save-jsonl discovery.jsonl
```

The discovery timer starts before hashing the source. It records the first stable chapter in memory and stops after discovery closes the file. Splitting and tagging run separately. Neither interval includes writing a manifest, library publication, drawing the reader or speaking. EPUB waits for a second full chapter or the end of candidate content because a final run of short sections can merge backward. PDF skips empty ranges and reports the first range containing text.

Discovery samples process PSS at the start, every 100 ms and after closing the source. Two samples mean no observation during extraction. The process retains an eager reference for parity and may retain allocations from earlier trials. Both prototypes keep the final chapter list. These readings cannot demonstrate bounded memory.

For the PDFium variant run `adb -s $serial shell am instrument -w -r -e class app.auloud.player.ingest.PdfiumBenchmarkTest $runner`. The first-range time includes opening the file and extracting up to 20 pages. Complete time includes closing it. The comparison normalizes paragraphs after timing. Only the benchmark uses [PdfiumAndroidKt 1.0.20](https://repo.maven.apache.org/maven2/io/legere/pdfiumandroid/1.0.20/) with the [wrapper and PDFium notices](https://github.com/johngray1965/PdfiumAndroidKt/blob/main/LICENSE).

For the separate Rust variant follow the [JNI build and test instructions](../../player/tools/p10/README.md). Between variants and after the last run, uninstall `$pkg.test` then `$pkg` with `adb -s $serial uninstall`. Verify the package list with `adb -s $serial shell pm list packages app.auloud.player`.

## Verification

- `scripts/verify.ps1 player` exited 0. Core reported 1,937 tests and Full reported 1,977. Each had zero failures and skipped three `NativeSentenceTest` cases because the DLL was unavailable. With the DLL loaded, all three cases passed in each flavor on a separate run. Lint reported zero errors and 64 warnings per flavor. License and manifest checks passed. Release APKs measured 6,740,890 bytes for Core and 61,131,822 bytes for Full.
- All four standard Core and Full debug and release APKs used `app.auloud.player`. DEX and ZIP scans found no PDFium or P10 code. Gradle used the debug key for the release builds because no release keystore was configured.
- Gradle rejected each native flag alone without `-PauloudPerformanceBenchmark`. It also rejected `-PauloudPdfiumBenchmark` and `-PauloudIngestJni` together with the performance flag enabled.
- The Tab A7 received only the isolated performance packages. Cleanup removed both and left the original Player installation intact.
- The UI smoke test remains open. On the read-only Pixel 8 emulator, `adb shell getprop` timed out after both a cold boot and Quick Boot. A separate five-minute retry also timed out, so no APK was installed on the emulator.
- The revised [Rust probe](../../player/tools/p10/README.md) passed all eight host tests, rustfmt and Clippy in both library and test modes. The Scribe comparison still returned exit code 2 with the same two disagreements.
- `scripts/verify.ps1 scribe` built the wheel and passed its lint checks and 1,434 tests. Two tests skipped because the Lessac Low model and symlink privileges were unavailable. The focused fixture, sentence, dialogue and extraction run passed all 113 tests.
- The unchanged Scribe tree failed the extra `uv run --locked --extra ui ruff check` and `ruff format --check` checks with 135 lint findings and 104 files needing formatting. The four P10 Python files passed both checks with `--config scribe/pyproject.toml`.
- In `scribe-rs`, `cargo fmt --all -- --check`, `cargo clippy --workspace --all-targets --locked -- -D warnings`, `cargo test --workspace --locked` and `cargo deny check` passed. The workspace passed 177 tests and ignored the opt-in live helper and speaker list performance tests.
