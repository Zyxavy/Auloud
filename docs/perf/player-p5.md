# P5 offline voice choices

Open **Settings > Choose voices**. Pick a tier, choose the narrator and dialogue voices and play a sample of each. These are global defaults. A book with its own saved voices keeps them.

| Choice | Behavior |
| --- | --- |
| Automatic | Starts with offline Android speech. After a device check it picks the fastest installed, verified pack that reaches 1.5 seconds of generated audio per second of work at normal speed. |
| Light | Uses installed Android voices that work offline. |
| Balanced | Uses the verified Piper Lessac Medium model with one voice for both roles. |
| High | Uses the verified Kitten Nano FP32 model with separate speaker choices. |

Balanced and High describe the available models. Listening quality has not been ranked. The core app supports Android voices only. Full requires a supported ARM process and the [P3 local packs](player-p3.md#model-provenance). The app ships no models. Use [paired Wi-Fi transfer](player-p5-lan.md) to install a verified pack. Check redistribution terms before sharing a pack.

## Check device speed

The check is optional and silent. It loads one verified model at a time, warms it with one sentence and times three different sentences. It divides the total PCM duration by the elapsed time. Piper uses two threads. Kitten uses four threads and alternates two speakers. Each model is released after its check. Preview also releases the model once it has the samples. The stored speeds belong to the verified model versions.

You can pick an untested tier manually. A slow result leaves the engine available for rendering. The check is a short local estimate. It excludes loading time and playback, includes pauses in the generated audio, and cannot predict sustained performance, faster playback or audio quality. See [P4](player-p4.md) for playback measurements.

## Reproduce

From the repository root, with the Android SDK configured, build the isolated debug apps and tests. Both flavors use `app.auloud.player.tierbench` and the matching `.test` package. Use one flavor at a time on an approved test device. Verify neither package exists before starting.

```powershell
Push-Location player
.\gradlew.bat -PauloudTierBenchmark :app:assembleCoreDebug :app:assembleCoreDebugAndroidTest :app:assembleFullDebug :app:assembleFullDebugAndroidTest
Pop-Location
$pkg = 'app.auloud.player.tierbench'
$flavor = 'core'
adb -s $serial install -r -t "player/app/build/outputs/apk/$flavor/debug/app-$flavor-debug.apk"
adb -s $serial install -r -t "player/app/build/outputs/apk/androidTest/$flavor/debug/app-$flavor-debug-androidTest.apk"
```

For Full, create the private directory with `adb -s $serial shell run-as $pkg mkdir -p files`. Stage only the verified `nano-fp32` and `piper` directories using the [P3 staging commands](player-p3.md#reproduce) with the tierbench package. The test reads private files and sends PCM to a silent recorder. The accessibility test uses a separate activity with fixed options and the production picker. On Android 8.1 and later this isolated activity can wake the display and show the synthetic picker over the lock screen. It never dismisses the lock screen. The production app does not include the activity.

```powershell
$runner = "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb -s $serial shell am instrument -w -e class app.auloud.player.tts.VoiceTierDeviceTest $runner
adb -s $serial shell am instrument -w -e class app.auloud.player.tierbench.VoiceTierAccessibilityTest $runner
```

Repeat for `full`. Remove only the two isolated packages after testing.

```powershell
adb -s $serial uninstall "$pkg.test"
adb -s $serial uninstall $pkg
adb -s $serial shell pm list packages $pkg
```

## Verification on the Galaxy Tab A7

[Raw instrumentation output and APK hashes](player-p5-device.txt) cover the muted previews and accessibility checks. The base revision was `6ad9c1c`. The SM-T500 ran Android 12 (API 31). The isolated debug builds used the P3 Piper Lessac Medium and Kitten Nano FP32 fixtures. The muted recorder checked both roles, saved selections and fallback after pack removal. The speed check chose Piper. These single runs check the recommendation logic and cold preview path. They do not measure application launch time, sustained throughput or listening quality.

The first accessibility runs could not locate Automatic. A retry found the lock screen in front of the test app. The picker test now associates child labels with the selectable parent, and only the isolated test host can display its synthetic choices over the lock screen. The first click read stale state. Refreshing both radio nodes until selection moved from Light to Automatic passed in Core and Full. After the run both isolated packages were absent and the production Player remained installed at version 2.1.6.

### Host checks

To include both real packs in the loopback receiver test, create `piper.zip` and `nano-fp32.zip` from the verified directories, with the model at each archive root. Set `AULOUD_REFERENCE_ZIPS` to the absolute directory containing both archives. The default suite also uses generated packs. The loopback check excludes physical Wi-Fi transfer.

```powershell
.\scripts\verify.ps1 player
Push-Location player
$dll = (Resolve-Path build/host-audio).Path
.\gradlew.bat "-PauloudHostAudio=$dll" :app:testCoreDebugUnitTest --tests '*NativeSentenceTest' :app:testFullDebugUnitTest --tests '*NativeSentenceTest'
Pop-Location
git diff --check
```

The first receiver runs exposed inconsistent parsing of non-multipart requests and a socket reset when a rejected pairing attempt still had a body in flight. The receiver now requires multipart uploads. Lockout tests send empty wrong-code requests and still attempt a valid bundle after lockout.

The final Player check passed 19 Python tests. Core ran 1,925 JVM tests and Full ran 1,965. Each skipped three JNI tests in the default configuration. All six passed with the host library. Both real archive uploads passed in each flavor. Both debug lint reports had zero errors and 65 warnings, the same count as P4. Both release builds used the debug signing fallback. All four license scans and both release manifest checks passed. The general UI smoke suite requires a dedicated emulator and was skipped.
