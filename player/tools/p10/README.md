<!-- SPDX-License-Identifier: Apache-2.0 -->
# P10 (#75) Isolated Rust Segmentation Prototype

Dependency-free Apache-2.0 Rust sentence boundary prototype for evaluating a shared native segmentation candidate against Player's `SentenceSplitter` and the Scribe/Player cross-platform segmentation contract (`docs/ingestion-rules.md` section 8).

The standalone Rust probe is outside the Cargo workspace. Only isolated debug builds with the explicit JNI flag package it.

## Files

- `segmenter.rs`: dependency-free Rust prototype (`std` only) with `#[cfg(test)]` host tests and a flat C ABI.
- `jni_bridge.c`: Android test-only C JNI bridge targeting `app.auloud.player.ingest.RustSegmenterBridge`.
- `build.py`: stdlib-only build and test driver (host `rustc --test` plus `arm64-v8a` and `armeabi-v7a` JNI shared libraries).

## C ABI contract

All boundary offsets are sorted, strictly increasing UTF-16 code unit offsets `[0, b1, ..., utf16_len]`. Blank paragraphs return `0`.

```c
uint32_t p10_abi_version(void); // returns 1

int32_t p10_segment_utf16(
    const uint16_t *units,
    size_t len,
    uint32_t *out_offsets,
    size_t out_cap
);

int32_t p10_segment_utf8(
    const uint8_t *bytes,
    size_t len,
    uint32_t *out_offsets,
    size_t out_cap
);
```

Return values:

- `>= 0`: total boundary count required (`0` for blank input, `>= 2` for non-blank input). Writes `min(count, out_cap)` entries into `out_offsets` when non-null. Retry with a larger buffer when `count > out_cap`.
- `-1`: invalid pointer/capacity arguments.
- `-2`: invalid UTF-8 input (`p10_segment_utf8` only).
- `-3`: length or boundary count exceeds `INT32_MAX`.

## JNI bridge contract

Target Kotlin object in `player/app/src/performanceDevice/java/app/auloud/player/ingest/RustSegmentationTest.kt`:

- Package: `app.auloud.player.ingest`
- Class: `RustSegmenterBridge`
- Methods:
  - `Java_app_auloud_player_ingest_RustSegmenterBridge_abiVersion(JNIEnv *, jobject) -> jint`
  - `Java_app_auloud_player_ingest_RustSegmenterBridge_segmentUtf16(JNIEnv *, jobject, jstring) -> jintArray`

`segmentUtf16` returns `null` on native error, an empty `IntArray` for blank text, or `[0, b1, ..., text.length]` in UTF-16 code units.

## Build and test commands

From the repository root, run the host tests and build both ARM JNI libraries. Use a Rust toolchain with the `aarch64-linux-android` and `armv7-linux-androideabi` targets. Set `ANDROID_NDK_HOME` to the NDK directory or pass `--ndk <path>`. For host tests alone, append `--test-only`.

```powershell
uv run --no-project --python 3.13 python player/tools/p10/build.py
```

Generated JNI library paths:

- `player/tools/p10/out/jniLibs/arm64-v8a/libauloud_p10_seg.so`
- `player/tools/p10/out/jniLibs/armeabi-v7a/libauloud_p10_seg.so`

## Android instrumentation

From the repository root, build both native libraries first. Then build the isolated APK pair.

```powershell
$jni = (Resolve-Path player/tools/p10/out/jniLibs).Path
player/gradlew.bat -p player -PauloudPerformanceBenchmark "-PauloudIngestJni=$jni" :app:assembleCoreDebug :app:assembleCoreDebugAndroidTest
```

For a second run in a 32-bit process, rebuild with `-PauloudTabE`. For each build, follow the [isolated APK install and cleanup steps](../../../docs/perf/player-p10.md#reproduce-on-android). Set `$serial` to the approved device serial and run the test after installation.

```powershell
adb -s $serial shell am instrument -w -r -e class app.auloud.player.ingest.RustSegmentationTest -e rustSegLib auloud_p10_seg app.auloud.player.performance.test/androidx.test.runner.AndroidJUnitRunner
```

Save the JSON after each `INSTRUMENTATION_STATUS: p10Segmentation=` prefix. Any difference in boundaries, text, spans or sentence IDs stops the run before timing. By default, the test warms both implementations once and alternates their order over five pairs with five corpus passes per side per pair. The ART allocation counter excludes native allocations.

Run `scribe\.venv\Scripts\python.exe player/tools/p10/compare_scribe.py` separately for Scribe parity. Exit 2 means the segmenters disagree.
