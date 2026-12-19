# P4 live speech on the Galaxy Tab A7

[Issue #69](https://github.com/Zyxavy/Auloud/issues/69) adds live playback for locally installed voices in the full Player. Android TTS stays the default. The core flavor uses Android TTS only.

## Playback

[P3](player-p3.md) screened the models for throughput. The full app checks the selected ONNX file's SHA-256 before streaming. Both roles must use Piper Lessac Medium (two threads, one voice) or Kitten Nano FP32 v0.8 (four threads, up to two speakers). Other combinations produce a notice. Android dialogue overrides apply only to Android speech. No models ship with Player. See [archive digests and license limits](player-p3.md#model-provenance).

Player queues four sentences ahead. One worker synthesizes a sentence at a time. The other writes mono PCM16 to AudioTrack and reports sentence boundaries from the playback head. The queue and unplayed track frames together hold at most four seconds or 256 KiB, whichever comes first. The native engine still returns one complete float sentence, which can be longer than four seconds. Model weights, that sentence, and the platform mixer sit outside the PCM limit.

Stopping retires the old request generation. A native call already running can delay the next request. Its result is discarded. A voice edit stops the stream and preserves the current sentence. Native synthesis has a 30-second watchdog and the playback head has a five-second stall timeout.

## Measurements

On December 19, 2026 the Galaxy Tab A7 (SM-T500, Android 12, API 31) ran all [15 trials](player-p4.jsonl) on AC power, starting at 100% battery and 32 degrees Celsius. The display was off at both ends of each trial. The isolated full debug APK came from the P4 working tree on `3d26757`. Its SHA-256 was `0b6e0fa70d06a176845efc179e880f8c2fb8e9ba9eb82789b58deec1e8aaa45a` and the test APK's was `061b894b54fbeba75fa720f6688494a65e5e2805d00e5f5904b85ae8d71ca5d8`. A subsequent watchdog change for a native call stuck across a seek was verified on the JVM. No native call hung in the tablet trials.

Values show median [minimum, maximum] across five rounds, except for pooled gaps and total underruns.

| Voice | First callback, ms | Peak app PSS, MiB | Gap p95 / max, ms | Underruns |
| --- | ---: | ---: | ---: | ---: |
| Android en-US-language | 3,914 [2,258, 5,066] | 134.1 [133.9, 137.4] | 1,565.9 / 1,643.9 | Unavailable |
| Piper Lessac | 3,490 [3,400, 3,630] | 260.8 [258.8, 264.0] | 2.1 / 3.1 | 5 |
| Kitten Nano FP32 | 3,594 [3,571, 3,932] | 260.5 [259.9, 261.4] | 1.5 / 1.8 | 5 |

Each neural run reached its four-second PCM limit (176,400 bytes for Piper and 192,000 for Kitten). Each recorded one underrun. Five Android callback gaps exceeded a second, all in rounds two and five. Start times overlap across engines. Keep Android as the default. A faster callback sequence alone cannot show that the neural voices sound smoother.

| Voice | Stop return, ms | Restart after seek at 1.5x, ms |
| --- | ---: | ---: |
| Piper Lessac | 1.25 [0.43, 1.31] | 1,755 [844, 1,799] |
| Kitten Nano FP32 | 1.08 [0.93, 1.27] | 4,146 [4,025, 4,152] |

Each fresh instrumentation process queues the same eight ferry sentences within a round. The weekday changes between rounds. Odd rounds run Android, Piper, Kitten and even rounds reverse that order. The system speech service and filesystem caches can stay warm. Kitten switches speakers each sentence. The other two use one voice.

The timer starts before driver creation, including local pack discovery and model hashing. First callback means Android's utterance start callback or the first observed advance of the neural playback head. The output is muted. These timings cannot establish acoustic onset, pronunciation, silence inside the generated samples or an audible gap. Each p95 is the nearest rank over 35 intervals from one done callback to the next start. Both callbacks can arrive in one poll. The 300 ms intentional pause, interrupted request and 1.5x replay follow the measured passage. Stop measures API return time. Restart measures the interval from return to the next playback start.

A sampler records app PSS and buffered bytes about every 100 ms through the passage. It can miss short peaks and excludes the separate Android speech service. PSS after shutdown can include asynchronous release and the extra seek test. These short runs cannot establish long-term memory growth. The underrun counter covers the whole passage through the last completion, including any starvation at the end. It does not locate the gap. Android TTS exposes no equivalent counter here.

## Reproduce

Use an approved device with neither test package installed. Set `$serial` and `$env:ANDROID_SERIAL` to its serial. Check the APK package names before installing.

```powershell
$pkg = 'app.auloud.player.streambench'
adb -s $serial shell pm list packages $pkg
Push-Location player
.\gradlew.bat -PauloudStreamBenchmark :app:assembleFullDebug :app:assembleFullDebugAndroidTest :app:lintFullDebug
Pop-Location
adb -s $serial install -t player/app/build/outputs/apk/full/debug/app-full-debug.apk
adb -s $serial install -t player/app/build/outputs/apk/androidTest/full/debug/app-full-debug-androidTest.apk
```

Use the [P3 private staging snippet](player-p3.md#reproduce) with `pkg = "app.auloud.player.streambench"` and only the verified `piper` and `nano-fp32` directories. Record the initial power state and switch the screen off. Run from the repository root with a fresh output directory.

```powershell
adb -s $serial shell am instrument -w -e class app.auloud.player.tts.StreamInterruptionTest "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
python player/tools/stream_benchmark.py --serial $serial logs/p4/final
python player/tools/stream_benchmark.py docs/perf/player-p4.jsonl
adb -s $serial uninstall "$pkg.test"
adb -s $serial uninstall $pkg
adb -s $serial shell pm list packages $pkg
```

Restore the initial display state. Only remove packages installed for this test.

## Verification

The first tablet interruption test failed because Media3 skipped release. Enabling the release command fixed it. The repeat passed with a real muted Piper driver and injected transient focus loss, gain and headset-disconnect events. The test confirmed resume after transient loss, pause after disconnect, sentence navigation and shutdown. Physical unplugging and competing audio apps remain untested. JVM tests cover transitions between rendered and streamed chapters, stalls, buffer limits, stale requests and voice changes. The device test used one passage per trial. Listening and end-to-end chapter transitions on hardware remain open.

During development the focused suite exposed a premature cancellation in the test setup and a simulated clock advancing faster than the fake sink could refill. The tests now wait for driver creation and written frames. The final Player check passed all 19 Python tests, 1,902 core and 1,932 full JVM tests. The three skipped JNI cases per flavor all passed separately with the host library. Both release APKs used the debug signing fallback. Four license scans and both manifest checks passed. Core, full and isolated full lint each reported 65 warnings and zero errors. The general UI smoke suite needs a dedicated emulator and was skipped. Both isolated packages were removed and production Player remained installed. The display started and ended off.

Ruff checks and formatting passed. Kotlin formatting was checked against adjacent code and the staged diff. Run from the repository root with the host audio library built.

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts/verify.ps1 player
Push-Location player
$dll = (Resolve-Path build/host-audio).Path
.\gradlew.bat "-PauloudHostAudio=$dll" :app:testCoreDebugUnitTest --tests '*NativeSentenceTest' :app:testFullDebugUnitTest --tests '*NativeSentenceTest'
Pop-Location
scribe/.venv/Scripts/ruff.exe check player/tools/stream_benchmark.py player/tools/test_stream_benchmark.py
scribe/.venv/Scripts/ruff.exe format --check player/tools/stream_benchmark.py player/tools/test_stream_benchmark.py
git diff --check 3d26757
```
