# Phase 3 · Android offline audio

[Issue 63](https://github.com/Zyxavy/Auloud/issues/63) targets 25% less assembly CPU time and 40% fewer allocated bytes. On a Galaxy Tab A7, the native path reduced median thread CPU time by **41.0%** and ART allocation volume by **48.0%**. Kotlin stays the default. Use `-PauloudNativeAudio` to package and enable the native path.

## Measurement

Samsung Galaxy Tab A7 SM-T500, Android 12 (API 31), arm64, plugged into AC. The test installed separately from Player. Both application and test package reported ART compilation status `speed`. The benchmark uses a non-debuggable build, release Rust code and the original Kotlin assembler from `8d78be0`, renamed at build time. The optimized kernel is in `279bc01`.

| Metric | Phase 1 Kotlin | Rust via JNI |
| --- | ---: | ---: |
| Thread CPU, ms | 176.36 (174.27 to 179.30) | 104.07 (101.99 to 105.24) |
| Elapsed, ms | 182.36 (180.02 to 184.51) | 106.81 (104.52 to 110.00) |
| ART allocated, MiB | 42.55 (37.77 to 50.78) | 22.11 (12.97 to 29.41) |

Cells show the median and range across [18 pairs](phase3-assembly.csv). Each of three instrumentation processes discarded four warmup pairs and measured six pairs, reversing order each time. All 36 measured runs passed. Process high-water RSS ranged from 170.45 to 170.59 MiB. The two implementations shared a process in each trial, so those peaks cannot be attributed to one implementation. ART counts process-wide managed allocations, including the fresh input byte arrays, and excludes native allocations and JNI scratch space.

The fixture has 100 one-sentence paragraphs alternating one second of 16 and 24 kHz mono PCM16. Sample values are quantized from `sin(i * 0.05)`. Narrator gain is 1.5, dialogue gain 1.25 and the chapter cap target 0.8. Both implementations read fresh copies of identical bytes twice. The collecting sink checks the peak and sample count. The test compares every timing, gain, peak, 3,600,000 output samples and 150,000 ms duration. This isolates assembly from file I/O, speech synthesis, playback and AAC encoding. It does not predict whole-book rendering time.

The initial debug run exaggerated the gain because ART left the app in verification-only mode. The first compiled JNI implementation took 152 ms against 134 ms for Kotlin. ARM disassembly showed redundant interpolation and two divisions for every sample even at 24 kHz. The optimized implementation skips interpolation at matching lengths, scales only the peak in the first pass and uses a reciprocal checked against all 65,536 PCM16 codes. The device comparison replaced only the JNI libraries in the signed benchmark build and recompiled both packages with ART. The tables compare each candidate with its own interleaved baseline.

## Behavior and ownership

The Apache-2.0 Rust crate has no third-party dependencies. Scribe uses its peak calculation. Android links the crate through the NDK bridge. Kotlin owns the sentence bytes, sample counts, timing, gains, optional output array, chapter state and MediaCodec. JNI borrows the arrays for one synchronous call, releases them before returning and retains no pointers. A null output requests the peak alone. Invalid lengths and nonfinite conversions stop assembly. An unavailable native library selects Kotlin. Pause and cancellation are checked between sentences on both passes. The encoder aborts unfinished output before handing control back to the job.

The tablet test interrupted an AAC export after the first sentence, checked that the temporary file was gone, resumed from the four unchanged spool files and sought to the final sentence with MediaPlayer. A separate test rejected corrupt spool data. The initial AAC export passed the Android model checks but failed independent validation. Four seconds of tones and pauses produced 4.096 seconds of AAC with all four tones shifted by about 85 ms.

After [D-253](../DECISIONS.md#d-253-remove-measured-aac-priming-before-muxing), Scribe validated the actual device bundle. FFprobe reported mono AAC-LC at 24 kHz, 94 frames and 4.010667 seconds. The later tones started at 1.000042, 2.000042 and 3.000042 seconds. The two corrected kernel builds had matching decoded PCM and timed-text hashes. The container bytes differed.

The export and seek test passed with the display off. Device state was Dozing before and after. This short test does not prove sustained background service behavior. Battery stayed at 100% on AC, so battery drain remains unmeasured. The 32-bit ARM build needs physical testing. Both temporary test packages were removed and the original Player remained installed.

## Verification

The Player changes through `ca4cdeb` were checked against `8d78be0`.

- Both JVM suites also passed with Kotlin selected by default. Two earlier Core runs failed in different `ReceiveServerTest` loopback requests on Windows (an aborted connection and a write error). Core passed unchanged with two Gradle workers and four JVM processors. The cause remains open.
- With native audio enabled, 1,874 Core and 1,903 Full JVM tests passed without skips. Both suites exercised the real Windows JNI library. Android lint reported zero errors and 65 warnings per flavor. The five driver tests, release builds, license scans and manifest checks passed. Both release APKs contained the arm64-v8a and armeabi-v7a libraries. They used the debug key because no release keystore was configured. The optional emulator UI journeys were skipped. Device evidence above comes from the isolated Core instrumentation build.
- Rust formatting, Clippy with warnings denied, Cargo deny and 174 workspace tests passed. The two ignored tests were run separately. The live helper passed. The unrelated 500-row Scribe cast-table probe passed in release at 14.15 ms p95. Debug exceeded its 100 ms limit even after Gradle stopped (146.14 ms p95).
- Scribe verification passed 1,424 tests. Two skipped because the Piper voice pair and Windows symlink privileges were unavailable. After tuning the shared kernel, all 34 focused audio tests passed with the rebuilt library. Ruff lint and formatting passed for the Android build helper.

## Reproduce

Use JDK 17, Android NDK 28.2.13676358 under `ANDROID_HOME`, uv and the pinned Rust toolchain. The optional Windows JNI tests use GCC and the stable GNU Rust toolchain. Start at the repository root.

```powershell
Push-Location scribe-rs
rustup target add aarch64-linux-android armv7-linux-androideabi
cargo fmt --all -- --check
cargo clippy --workspace --all-targets --locked -- -D warnings
cargo test --workspace --locked
cargo test --release --locked -p scribe-ui --test cast_table_probe -- --ignored --nocapture
cargo deny check
Pop-Location
uv run --no-project --python 3.13 python player/tools/build_audio.py --windows --out player/build/host-audio
$env:ORG_GRADLE_PROJECT_auloudHostAudio = (Resolve-Path player/build/host-audio).Path
$env:ORG_GRADLE_PROJECT_auloudNativeAudio = 'true'
./scripts/verify.ps1 player
Remove-Item Env:ORG_GRADLE_PROJECT_auloudNativeAudio
Push-Location player
./gradlew.bat :app:testCoreDebugUnitTest :app:testFullDebugUnitTest
Pop-Location
./scripts/verify.ps1 scribe
git diff --check 8d78be0
```

For an authorized test device, build in `player/` with `./gradlew.bat -PauloudNativeAudio -PauloudIsolatedTests :app:assembleCoreDebug :app:assembleCoreDebugAndroidTest`. Install the two Core debug APKs after confirming the package IDs end in `.phase3` and `.phase3.test`. Run the export test and copy `files/phase3` from the app with binary-safe `adb exec-out run-as app.auloud.player.phase3 cat` for each file. Run `uv run scribe validate <bundle-directory>` from `scribe/` on the resulting bundle.

For the benchmark, add `-PauloudAudioBenchmark` to the same Gradle command. The baseline commit must be available locally. Install both rebuilt APKs, then run the compilation and measurement commands. Repeat instrumentation three times and collect the `audioMeasurements` rows. Use the device serial in `ANDROID_SERIAL`.

```powershell
$runner = 'app.auloud.player.phase3.test/androidx.test.runner.AndroidJUnitRunner'
# Export build
adb shell am instrument -w -r -e class app.auloud.player.render.NativeExportTest $runner
# Benchmark build
adb shell cmd package compile -m speed -f app.auloud.player.phase3
adb shell cmd package compile -m speed -f app.auloud.player.phase3.test
adb shell am instrument -w -r -e class app.auloud.player.render.NativeAssemblyTest $runner
```
