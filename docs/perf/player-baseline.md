# Player performance baseline

[P1](https://github.com/Zyxavy/Auloud/issues/66) measures import latency, process memory and offline Android speech callbacks. Use the same build variant, voice, device, battery state and fixture size on both sides of a comparison. Stop other benchmarks first.

## Galaxy Tab A7 results

The first chapter became available late in both 100-unit imports. The median time to publication was 598 ms for EPUB and 1,726 ms for PDF. P2 should measure how much earlier the first chapter can open while preserving the finished book.

Measured on 2026-12-18 with a Samsung SM-T500, Android 12 API 31, AC power, 100% battery, thermal status 0. Battery temperature was 29.5 C before the first series and 30.0 C before the second. The baseline was `d22eb17`, whose tree matches merge `fcbca4c`. Benchmark code is in `0416e3d`. Each series ran five EPUB imports, then five PDF imports, then five speech trials in one instrumentation process. The generated prose includes dialogue. One EPUB unit is one spine chapter. One PDF unit is one text page. Player groups 20 PDF pages per chapter.

Numbers show the median followed by the observed range. PSS is Android's proportional share of resident memory, sampled about every 100 ms during import. It includes the process baseline. These results do not demonstrate bounded memory or compare two implementations.

| Fixture | First available, ms | Complete, ms | Warm reopen, ms | Sampled peak PSS, KiB |
| --- | ---: | ---: | ---: | ---: |
| EPUB 20 chapters | 201 [164, 365] | 247 [223, 481] | 14 [9, 21] | 40,758 [29,755, 64,651] |
| EPUB 100 chapters | 598 [510, 939] | 785 [729, 1,269] | 14 [5, 21] | 36,431 [29,459, 74,223] |
| PDF 20 pages | 536 [412, 1,087] | 548 [430, 1,110] | 30 [21, 39] | 47,184 [35,447, 63,377] |
| PDF 100 pages | 1,726 [1,652, 2,620] | 1,864 [1,748, 2,698] | 18 [12, 21] | 46,685 [44,099, 50,943] |

Google Android TTS used the offline voice `en-US-language`. First callback took 103 ms [62, 117] in series one and 105 ms [68, 119] in series two. The p95 callback gaps were 2 and 3 ms across 35 gaps per series. Neither series measured audible onset. The Tab E, neural voices and screen-off endurance remain unmeasured here.

[20-unit capture](player-p1-20.txt) and [100-unit capture](player-p1-100.txt) preserve the runner records. Run the report command below against either capture with the corresponding count. The first parser skipped rows prefixed by the test class name. A regression test now covers that output. Both original captures passed without discarding trials. Both test packages were removed and the installed Player remained.

- Core APK SHA-256 `4AB1B9CBB1FE8276A78FD818244314B38F261374BB76DE6946343E7D2813576E`
- Test APK SHA-256 `B4EFD70D594C184EE0E9E67C7E80F7ECE7B38CD9A53F3049807DB5E3BF7D10B1`

## Verification

`./scripts/verify.ps1 player` passed both JVM suites, Android lint, both release builds, license scans and manifest checks. The local release builds used the debug signing fallback. Core passed 1,876 tests and full passed 1,905. Each skipped three native tests by default. All six passed separately with `-PauloudHostAudio` pointing to the host DLL directory and `--tests '*NativeSentenceTest'` for each variant. The general UI smoke journey requires a dedicated emulator and was skipped. Both device instrumentation tests passed at both sizes.

The extra `-PauloudPerformanceBenchmark :app:lintCoreDebug` run passed. After the parser fix, all nine driver tests passed via `uv run --no-project --python 3.13 python -m unittest discover -s player/tools`. Ruff check and format check passed on the two new Python files. Kotlin was checked against adjacent code and Android lint. `git diff --check` passed.

## Reproduce on an approved test device

Build from `player/` with JDK 17. The opt-in property uses `app.auloud.player.performance` and its test package. It disables debugging in this debug variant. These numbers describe that variant only.

```powershell
.\gradlew.bat -PauloudPerformanceBenchmark :app:assembleCoreDebug :app:assembleCoreDebugAndroidTest
adb devices -l
```

Set `$serial` to the approved device. Stop if either performance package already exists. Keep the ordinary Player installed. Record the commit, APK hashes, Android build, power and thermal state alongside the captures.

```powershell
adb -s $serial shell pm list packages app.auloud.player.performance
adb -s $serial install app/build/outputs/apk/core/debug/app-core-debug.apk
adb -s $serial install app/build/outputs/apk/androidTest/core/debug/app-core-debug-androidTest.apk
$classes = 'app.auloud.player.ingest.ImportBaselineTest,app.auloud.player.tts.SpeechBaselineTest'
$runner = 'app.auloud.player.performance.test/androidx.test.runner.AndroidJUnitRunner'
foreach ($size in 20,100) {
    $file = "build/p1-$size.txt"
    adb -s $serial shell am instrument -w -e class $classes -e trials 5 -e count $size $runner |
        Out-File -Encoding utf8 $file
    uv run --no-project --python 3.13 python tools/performance_report.py $file --count $size --trials 5
    if ($LASTEXITCODE) { throw "Incomplete run. Inspect $file" }
}
```

Only remove packages installed for this run, including after a failed test.

```powershell
adb -s $serial uninstall app.auloud.player.performance.test
adb -s $serial uninstall app.auloud.player.performance
```

## Interpret the measurements

Each import gets fresh storage and a new Room database. The timer starts after fixture generation and database setup. First measures library publication after the first chapter has moved into place. Complete includes validation. Warm reopen reads the library row, manifest and first chapter after import. It excludes Compose layout and display. Sampled process PSS includes prior heap retention and can miss peaks between samples. It excludes the separate speech service.

The speech test uses the installed offline default voice or an explicit `-e voice` name. It warms the driver once and queues eight muted sentences per trial at normal speed. First callback starts at the first speak request. Gap is the next start callback minus the previous done callback. The report pools seven gaps per trial and uses nearest rank for p95. There are no deliberate pauses or voice changes. These timings exclude the reader UI, audio output latency and acoustic onset. Use [live_voice_probe.py](../../player/tools/live_voice_probe.py) for the full debug reading flow.

Keep raw instrumentation output even when the runner fails. A missing voice, failed import, missing trial or out-of-order callback invalidates the combined report.
