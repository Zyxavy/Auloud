# Phase 4. Bundle validation and Player search

[Issue 64](https://github.com/Zyxavy/Auloud/issues/64) starts from `7e43663`. Shared validation landed in `dd28b21`. The search candidate and benchmark are in `2e0087c`.

## Shared rules

The `scribe-spec` crate defines the version gates, format and speaker allowlists, render states and permitted states for every combination of rendered and unrendered chapters. Its bindings test compares the checked-in Python and Kotlin tables with fresh output. An empty book still fails the separate chapter-count check. To regenerate after an agreed contract change, run `$env:AULOUD_WRITE_BINDINGS='1'` and `cargo test -p scribe-spec --test bindings` in `scribe-rs/`, then remove the environment variable before verification.

Both validators agreed on the verdict for all 56 [fixtures](../../spec/fixture-verdicts.tsv). Scribe compares complete [diagnostics](../../parity/expected/) with its validator and uses probe fixtures for placeholder audio. The matrix pairs its first file and rule with a real Player diagnostic. The first reported error can differ when a fixture violates several rules. Player checks importable structure, local files and source hashes. Scribe additionally checks encoded media.

For real media the comparison example encoded two seconds of a 440 Hz tone at 24 kHz mono. Both implementations found 86 packets, agreed on CBR versus VBR and reported 64,000 bps for CBR. Native frame duration was 2,064 ms for both files. FFprobe reported 2,000 ms. VBR bitrate was 14,604 versus 15,349 bps. Native inspection declined truncated MP3, invalid bytes and AAC. FFprobe accepted the truncated stream but reported a packet size mismatch. FFprobe remains the production authority, including for AAC. The Rust walker cannot verify the decoded payload or account for gapless trimming.

## Search behavior

The first disk-backed prototype was slower than parsing because it opened both a source file and a cache file per chapter. The final Kotlin index lives in the search dialog. It builds while scanning, stops at the existing 100-hit limit and holds one decoded chapter at a time. A 16,384-bit filter stores hashes of case-folded character triples. A missing triple rules a chapter out. Possible matches, short queries and supplementary characters still use the original Kotlin substring check. Hash collisions can add work. They cannot create a hit.

Each query checks the manifest and relevant chapter bytes with SHA-256. This catches edits with unchanged length or timestamps. Non-streaming storage uses the bounded text reader. Changed content forces a new scan. A changed manifest clears the book index. Missing files are counted and unreadable chapters do not reuse cached hits. Passage navigation reloads live text and timing. Closing the dialog discards all entries.

Filters use 120 KiB on the 60-chapter benchmark and at most 2 MiB for 1,024 chapters. Chapters beyond that cap still scan. The digest buffer is 64 KiB. The index writes no files. Heap samples include the VM, test fixture, both search objects and garbage awaiting collection. They cannot isolate retained index cost.

## Measurement

The benchmark generates 60 chapters of 500 sentences. The common query hits the 100-result cap in chapter one. The rare query has three matches in chapters 17, 42 and 58. The missing query has none. A fourth series changes the missing query on each pair to bypass the last-result cache. The baseline runs the original loader and matcher with indexing disabled in the same build. Each series warms up three pairs then alternates order over nine measured pairs. Each pair must return equal results. The build measurement includes the first indexed rare query. Search times exclude dialog debounce and UI rendering.

### Galaxy Tab A7 results

Luna ran the isolated, non-debuggable Core build on a Samsung SM-T500, Android 12 (API 31), at 100% on AC. The power snapshot reported Dozing. Both packages were compiled with ART `speed`. Three fresh instrumentation runs passed. Each row below shows the median and range of 27 pairs from the [raw measurements](phase4-search.csv). Every indexed query beat its paired scan. The 80% reduction target was met for full-book searches. The capped common query missed it.

| Query | Scan, ms | Indexed, ms | Median reduction |
| --- | ---: | ---: | ---: |
| Common, 100 results | 8.085 (5.346 to 10.405) | 2.220 (0.586 to 3.206) | 72.5% |
| Rare, 3 results | 267.808 (236.269 to 295.240) | 10.042 (8.350 to 16.506) | 96.3% |
| Missing | 255.967 (227.928 to 276.453) | 10.030 (9.101 to 15.266) | 96.1% |
| Different missing term each time | 250.854 (238.653 to 270.813) | 11.749 (9.608 to 17.384) | 95.3% |

Initial indexing took 406.04 ms median (397.60 to 406.84 ms). It adds work on the first query. The common term reaches the limit in a single chapter and offers less work to skip. The changing-term series rules out reuse of the last result as the sole explanation for the improvement. No device CPU profiling was performed. Keep search in Kotlin.

The largest sampled managed heap was 98.13 MiB during both scan and indexed intervals. The CSV repeats per-series peaks and per-run build measurements on each pair. The benchmark sampled the entire app files directory, which grew by 0 or 32 bytes during the series. The cause of those 32 bytes is unknown. No search index is persisted. The temporary test packages were removed and the original Player remained installed.

### Windows JVM check

A separate [nine-pair JVM run](phase4-jvm.txt) on a Core i5-13500HX with JDK 17 and four JVM processors measured 251.62 ms for initial indexing. The median reductions were 64.6% common, 76.1% rare, 78.3% missing and 77.2% changing. These results also fall short of 80%. The tablet is the target platform. The measurements cover query execution within an open dialog. They exclude typing, opening the book and cold application startup.

## Verification

- Five Player driver tests passed. The Core and Full JVM suites passed 1,879 and 1,908 tests respectively, with the host audio library enabled. The opt-in benchmark ran separately. Android lint found zero errors and 65 warnings in each flavor. Both release APKs built with debug signing because the release keystore was absent. License scans and manifest checks passed. The dedicated emulator UI journeys were skipped. The device benchmark ran on Core.
- All three Scribe shards passed across 99 test files. There were 1,425 passes and two skips for the absent Piper voice pair and missing Windows symlink privileges. The initial unsharded run was superseded after the fixture matrix changed. The wheel build and Ruff lint and formatting passed.
- The Rust workspace passed formatting, Clippy, Cargo deny and 177 tests. Both ignored tests passed separately, including the live helper and the release cast-table probe. The five real media cases passed the comparison checks. No desktop integration or dependency changes were needed.
- The search checks cover edits with the same byte count, replacement, removal, unavailable source files, text-only storage, Unicode case folding, cancellation, result limits and navigation. An interim test failure exposed a damaged ellipsis in the excerpt. The original character was restored before the final runs.

## Reproduce

Run from the repository root with the project toolchains and FFmpeg installed.

```powershell
Push-Location scribe-rs
cargo fmt --all -- --check
cargo clippy --workspace --all-targets --locked -- -D warnings
cargo test --workspace --locked
cargo deny check
cargo run --locked -p scribe-spec --example compare_mp3
cargo test --locked --release -p scribe-ui --test cast_table_probe -- --ignored --nocapture
$env:AULOUD_TEST_HELPER=(Resolve-Path ../scribe/.venv/Scripts/python.exe).Path
$env:AULOUD_TEST_MODELS=(Resolve-Path ../scribe/models).Path
cargo test --locked -p scribe-client --test live_helper -- --ignored --nocapture
Pop-Location
Push-Location scribe
$files = 'bundle/models.py','bundle/rules.py','bundle/validate.py','tests/test_fixture_verdicts.py'
uv run --locked --extra ui ruff check @files
uv run --locked --extra ui ruff format --check @files
Pop-Location
1..3 | ForEach-Object { ./scripts/verify.ps1 scribe -Shard "$_/3" }
# The optional Windows host JNI library is built as in Phase 3.
$env:ORG_GRADLE_PROJECT_auloudHostAudio=(Resolve-Path player/build/host-audio).Path
$env:JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=4'
$env:GRADLE_OPTS='-Dorg.gradle.workers.max=2 -Dorg.gradle.jvmargs=-Xmx4g'
./scripts/verify.ps1 player
git diff --check 7e43663
Push-Location player
$env:AULOUD_SEARCH_BENCHMARK='1'
./gradlew.bat :app:testCoreDebugUnitTest --tests '*BookSearchBenchmarkTest' --rerun
Remove-Item Env:AULOUD_SEARCH_BENCHMARK
./gradlew.bat -PauloudSearchBenchmark :app:assembleCoreDebug :app:assembleCoreDebugAndroidTest
Pop-Location
```

On an authorized device install only the isolated Core APKs. Check the package names before installation. Use `ANDROID_SERIAL` to select the device. Capture the `searchMeasurements` rows and test verdict from each run. Remove only the packages installed for this benchmark.

```powershell
adb shell cmd package compile -m speed -f app.auloud.player.phase4
adb shell cmd package compile -m speed -f app.auloud.player.phase4.test
$runner = 'app.auloud.player.phase4.test/androidx.test.runner.AndroidJUnitRunner'
adb shell am instrument -w -r -e class app.auloud.player.reader.DeviceSearchBenchmarkTest $runner
```
