# P8 screen-off playback and 32-bit assembly

## Scope

[Issue 73](https://github.com/Zyxavy/Auloud/issues/73) tests two different paths. Live playback uses Android speech or the verified Piper Lessac Medium pack from [P4](player-p4.md). Rust accelerates offline chapter assembly only. Changing that flag cannot fix Android speech gaps.

The Samsung Galaxy Tab A7 SM-T500 runs Android 12 (API 31). The isolated Full APK contains only armeabi-v7a libraries. Android reported ARM speed compilation and the harness rejected 64-bit processes. This exercises the 32-bit ABI on a 64-bit-capable SoC. It does not reproduce Tab E hardware. The baseline revision was 9e62fdc with the P8 working tree. SHA-256 digests of the measured APKs follow.

- App `002f6e8cef2ea1534c44ae061c24fdb5ddd47bc58cca78a67f3870998a61b5d4`
- Instrumentation `1a779775c0afc4def832b9e022984fd5fbb4143146d93ed274606ed44a6342da`

### Assembly

Each side reads the same generated 100-sentence chapter twice per iteration. The three PCM16 tones use 16, 22.05 and 24 kHz. With pauses the output contains 3,600,000 samples (150 seconds). The preflight compares every float sample by SHA-256 plus the complete timing, gain and peak results. Each timed iteration checks read count, result equality, completion and sample count. The sink counts samples and measures peak. The test excludes synthesis, AAC encoding and export. Repeated reads can hit the filesystem cache.

The five pair orders are Kotlin/native, native/Kotlin, Kotlin/native, native/Kotlin and Kotlin/native. Thread CPU covers the caller. Process CPU includes other threads such as garbage collection. Elapsed time includes waiting. Charge change is device-wide and includes background activity. A counter that cannot resolve differences between trials cannot support a change to the default. Require parity, a repeatable CPU improvement and a clear unplugged energy result before changing D-254.

### Playback

The test drives StreamPlayer with its production focus and wake-lock handling. It uses a generated chapter of numbered ferry trips with no added pauses, muted at the player and voice levels. Piper also mutes its audio sink. Each voice uses a fresh driver, Android first. The harness observes utterance events before forwarding them. It stops on unexpected IDs, missing completions, an error or a 30-second stall. At the deadline the last sentence may be in progress. The test pauses, stops and releases the player and checks the lock.

Every 30 seconds the harness samples app PSS, process CPU, battery temperature, charge, level, plug state, thermal status, display state, wake lock and neural underruns. PSS excludes the external Android speech process. Compare median PSS in the first and last sixths. Callback gaps run from completion to next start. They do not measure audible silence. Start intervals also depend on spoken numbers and cadence. Thermal status reports Android's throttling assessment. Battery temperature is a separate measurement.

The interruption test injects transient focus loss and return, permanent loss and return, and a noisy-route event. Only transient loss auto-resumes. The test also checks manual recovery, seeking, completion and wake-lock release. It does not place a real call or physically remove headphones. The harness runs under instrumentation and does not cover the foreground service being killed or chapter changes.

## Compiled AC checks

[Assembly records](player-p8-ac-assembly.jsonl) cover five alternating pairs on AC with five chapters per side. Values are median (minimum to maximum). Battery percentage stayed at 98% during the voice checks. No drain estimate comes from these runs.

| Five chapters | Kotlin | Rust via JNI |
| --- | --- | --- |
| Elapsed ms | 1,091 (1,086 to 1,138) | 688 (676 to 704) |
| Process CPU ms | 1,670 (1,669 to 1,762) | 1,024 (999 to 1,096) |
| Thread CPU ms | 1,036 (1,034 to 1,061) | 660 (651 to 664) |

The [Android](player-p8-ac-system.jsonl) and [Piper](player-p8-ac-piper.jsonl) smoke checks ran for 35 seconds each. They completed seven and eight sentences respectively. Their longest callback gaps were 4 and 1 ms. These runs establish that the harness works on AC. They are too short for an endurance comparison.

## Unplugged assembly

The [raw measurements](player-p8-battery-assembly.jsonl) contain five alternating pairs. Each side assembled 500 copies of the chapter, emitting 1.8 billion samples. All ten sides passed parity and work checks. The tablet reported no thermal throttling at the sampled boundaries. Battery temperature rose from 30.5 to 32.0 degrees C.

| 500 chapters | Kotlin | Rust via JNI |
| --- | ---: | ---: |
| Elapsed seconds | 108.149 (107.423 to 116.295) | 68.141 (67.074 to 72.332) |
| Process CPU seconds | 162.759 (161.427 to 189.152) | 105.005 (100.158 to 120.838) |
| Thread CPU seconds | 102.608 (102.306 to 104.476) | 64.013 (63.899 to 64.983) |

The median elapsed time fell 37.0% and process CPU fell 35.5%. The charge counter moved once by 70,630 microampere-hours during the first Kotlin trial and stayed unchanged for the other nine trials. The battery level moved from 99% to 98%. Both sides have a median recorded charge change of zero. This resolution cannot distinguish their energy costs. Keep Kotlin as the default and Rust opt-in.

The first attempt finished assembly at 16:09 local time. The setup lock had been released before Android speech initialized. The readiness deadline expired with no speech samples and instrumentation stopped at 16:14, before USB was reconnected. This is consistent with a suspended transition, though the trace does not prove the cause. The old Piper file came from the AC smoke check and is excluded. The revised harness holds a bounded transition lock until the player's lock is acquired. It also waits for stable screen-off power conditions for five seconds and timestamps playback before starting the player. The revised instrumentation APK has SHA-256 `704e67a643551b53e08f897a7feb02fd1477521f4393e6fd76d77d7993ceb07c`.

## Revised handoff on AC

The screen-off rerun passed [five assembly pairs](player-p8-final-assembly.jsonl) and two 35-second playback checks. [Android speech](player-p8-final-system.jsonl) and [Piper](player-p8-final-piper.jsonl) each completed eight sentences. First callbacks took 3,257 and 5,339 ms respectively. Maximum callback gaps were 7 and 1 ms. There were no focus events, no sampled lock loss and zero Piper underruns. The system engine does not expose an underrun count.

Piper app PSS rose from 46,768 KiB before the first callback to 208,301 KiB, then fell to 134,897 KiB. Three samples include model initialization and cannot establish a leak. Android speech app PSS ranged from 45,073 to 49,253 KiB. Battery level stayed at 98% on AC. Both isolated test packages were removed after data retrieval.

## Remaining evidence

The one-hour Android and Piper sessions remain open by request. Short checks cannot establish sustained playback, memory growth, hourly energy use or thermal slowdown. The hardware interruption checks still need a physical headset change and a real call. A future retry can omit assembly by passing `-e loops 0` and use the revised transition lock.

## Verification

The first debug pilot showed an implausibly large native advantage. Android reported `status=verify` even after the compile command returned success. The measurements above use the non-debuggable app with `status=speed`. The first compiled attempt failed when the display woke. Repeating the trial with the display off passed. The setup and retrieval APK is debuggable and uses the same signing key. Only the benchmark APKs run the measured workload.

Before the fix, `-PauloudNativeAudio=false` generated `NATIVE_AUDIO = true`. The Gradle regression check now tests absent, bare, true, false and invalid arguments. Bare and true opt in. False and absent select Kotlin. Invalid values fail configuration. The initial PowerShell check mishandled Cargo progress on stderr. The final check tests the process exit code and generated value.

From the repository root, `scripts/verify.ps1 player` passed 23 Python tests, 1,931 Core JVM tests and 1,971 Full JVM tests with P5 reference ZIPs available. Each flavor skipped three native tests by default. The command below passed all six. Both lint checks reported zero errors and 65 warnings each. Both releases used the debug signing fallback. All four license scans and both manifest checks passed. This first run skipped emulator UI. The subsequent [P9](player-p9.md) combined gate covered the same Player changes with emulator UI and passed.

```powershell
git diff --check
scribe/.venv/Scripts/ruff.exe check --config scribe/pyproject.toml player/tools/*endurance*.py
scribe/.venv/Scripts/ruff.exe format --check player/tools/*endurance*.py
Set-Location player
$dll = (Resolve-Path build/host-audio).Path
.\gradlew.bat "-PauloudHostAudio=$dll" :app:testCoreDebugUnitTest --tests '*NativeSentenceTest' :app:testFullDebugUnitTest --tests '*NativeSentenceTest'
```

## Reproduce

Use an approved device with the two isolated package names free. Confirm the serial and power state first. From the repository root run the following on Windows.

```powershell
.\player\tools\check_native_audio.ps1
Set-Location player
$pkg = 'app.auloud.player.streambench'
$runner = "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
$bench = @('-PauloudNativeAudio=true','-PauloudTabE','-PauloudStreamBenchmark')
.\gradlew.bat @bench :app:assembleFullDebug :app:assembleFullDebugAndroidTest
Copy-Item app/build/outputs/apk/full/debug/app-full-debug.apk $env:TEMP/p8-stage.apk
adb -s $serial install -t $env:TEMP/p8-stage.apk
```

Stage only the verified Piper pack in `files/voices/piper` using the [P3 staging method](player-p3.md#reproduce) with the streambench package. The model SHA-256 must be `4ba07d8549906668ee855fd9abf9faf66c5db74742712ff026a159f7277fca9f`. Keep the signing key and version code unchanged. Updating the isolated app in place preserves its private files.

```powershell
.\gradlew.bat @bench -PauloudEndurance :app:assembleFullDebug :app:assembleFullDebugAndroidTest
adb -s $serial install -r -t app/build/outputs/apk/full/debug/app-full-debug.apk
adb -s $serial install -r -t app/build/outputs/apk/androidTest/full/debug/app-full-debug-androidTest.apk
adb -s $serial shell cmd package compile -m speed -f $pkg
adb -s $serial shell cmd package compile -m speed -f "$pkg.test"
adb -s $serial shell dumpsys package dexopt | Select-String "streambench" -Context 0,2
adb -s $serial shell input keyevent KEYCODE_SLEEP
adb -s $serial shell am instrument -w -e class app.auloud.player.tts.StreamInterruptionTest $runner
$trial = 'app.auloud.player.tts.EnduranceTest'
adb -s $serial shell am instrument -w -e class $trial -e seconds 35 -e loops 5 $runner
```

Check for `arm: [status=speed]` on the host. Record the starting display state and restore it after the experiment. Save the AC files before starting another trial. To retrieve results after instrumentation ends, reinstall the staging APK in place. Reinstall and compile the non-debuggable build again before measuring.

```powershell
adb -s $serial install -r -t $env:TEMP/p8-stage.apk
adb -s $serial shell run-as $pkg cat files/p8/status
foreach ($file in 'assembly','system','piper') {
    adb -s $serial shell run-as $pkg cat "files/p8/$file.jsonl" |
        Where-Object { $_ } | Set-Content -Encoding ascii "$file.jsonl"
}
python tools/endurance_report.py assembly.jsonl --assembly
python tools/endurance_report.py system.jsonl --seconds 35
python tools/endurance_report.py piper.jsonl --seconds 35
```

For the unplugged session launch without waiting for the host shell. Unplug within ten minutes and leave the screen off. Allow time for five pairs plus two full hours of speech. Do not reinstall the staging APK until instrumentation finishes. Check the status file for `passed` and rerun the reports with 3600 seconds. After saving results uninstall only the isolated packages.

```powershell
adb -s $serial shell am instrument -e class $trial -e unplug true -e loops 500 -e seconds 3600 $runner
# After reconnecting
adb -s $serial shell pidof $pkg
adb -s $serial shell dumpsys power | Select-String "Auloud:"
# Retrieve the files as above before cleanup
adb -s $serial uninstall "$pkg.test"
adb -s $serial uninstall $pkg
adb -s $serial shell pm list packages app.auloud.player
```
