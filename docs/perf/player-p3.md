# P3. Which voices can keep up with narration?

[Issue 68](https://github.com/Zyxavy/Auloud/issues/68) uses 1.5 seconds of generated audio per second of synthesis as a screening threshold at normal speed. The extra half second gives the next sentence time to arrive. This test leaves Player's live voice selection and queue unchanged.

## Which voices to try next

**Piper Lessac with two threads** cleared the threshold in every short and long trial. It is the strongest candidate here for a live queue experiment with a locally supplied model. The model's redistribution terms remain unresolved. **Kitten Nano FP32 with four threads** cleared the threshold in all five longer trials and fell just below it on short sentences. Test startup buffering and short dialogue before offering it for live reading. Keep Micro and Nano INT8 for offline rendering on this device.

Keep Android System TTS as the live default. Its file export path exceeded 1.5x in one of five longer trials. Player's live path uses a different API. These measurements cannot establish audible startup, gaps, background reliability or how natural any voice sounds. Listening quality is deferred.

## Fresh sentences

Each of the [15 longer trials](player-p3-sustained.jsonl) generated 48 distinct warm sentences. Values are median [minimum, maximum] across five trials. Synthesis time sums warm calls. Speeds measure audio seconds per synthesis second, including any pauses in the generated audio. Kitten produced a median 135.3 seconds for the same words that took Piper 78.4 seconds and System 84.1 seconds. A longer recording gives the engine more time to prepare the next sentence at normal playback speed.

| Voice | Threads | Synthesis, s | Warm speed | First 24 | Last 24 | Peak PSS, MiB |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Kitten Nano FP32 | 4 | 80.6 [80.1, 81.4] | 1.68 [1.66, 1.68] | 1.68 [1.66, 1.69] | 1.67 [1.67, 1.69] | 272.9 [271.4, 281.6] |
| Piper Lessac | 2 | 32.5 [32.2, 32.9] | 2.41 [2.40, 2.42] | 2.40 [2.40, 2.41] | 2.41 [2.39, 2.44] | 285.9 [282.9, 288.8] |
| System | Auto | 86.7 [55.1, 96.8] | 0.97 [0.87, 1.53] | 0.94 [0.87, 1.47] | 0.96 [0.87, 1.59] | 148.1 [147.5, 151.1] |

For each trial, divide second-half speed by first-half speed and subtract one. Median change was -0.4% [-1.1%, +0.5%] for Nano FP32, +0.3% [-0.2%, +1.4%] for Piper and +1.7% [-3.2%, +30.3%] for System. Every range includes both gains and losses. The first complete sentence took 3,389 ms [3,375, 3,647] for Nano FP32, 3,156 ms [3,103, 3,759] for Piper and 6,351 ms [4,854, 7,057] for System.

Android thermal status was zero at both ends of all 85 trials. Battery temperature rose from 30 to 33 degrees Celsius during the short trials and from 33 to 34.5 during the longer trials on AC power. These are battery readings. The experiment cannot rule out CPU throttling over a chapter. Reversing order puts the last configuration of a round first in the next one, with no cooldown.

## Short sentences and voice switches

[All 70 short trials](player-p3-complete.jsonl) passed on December 19. Each cell shows the median [minimum, maximum] of five trials. Warm speed is audio seconds per synthesis second. First PCM includes load. PSS measures the app process. The repeat column shows the first call minus its immediate repeat in milliseconds, taking the median of both pairs within each trial. A positive value means the repeat finished sooner.

| Voice | Threads | Load, ms | First PCM, ms | Warm speed | Peak PSS, MiB | Repeat saving, ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Kitten Micro | 1 | 3133 [2548, 3245] | 9985 [7834, 10168] | 0.32 [0.32, 0.42] | 267.1 [267.0, 267.2] | 30 [18, 61] |
| Kitten Micro | 2 | 3151 [2539, 3266] | 8219 [6475, 8371] | 0.43 [0.43, 0.56] | 267.2 [267.0, 267.8] | 12 [8, 19] |
| Kitten Micro | 3 | 2542 [2540, 3154] | 6123 [6097, 7768] | 0.62 [0.48, 0.62] | 268.0 [267.3, 268.2] | 5 [-3, 15] |
| Kitten Micro | 4 | 2598 [2517, 2651] | 5993 [5896, 6056] | 0.65 [0.65, 0.65] | 267.8 [267.2, 268.7] | 7 [-7, 20] |
| Kitten Nano FP32 | 1 | 2020 [1572, 2276] | 7316 [5573, 7591] | 0.47 [0.47, 0.62] | 259.8 [259.5, 260.5] | 0 [-8, 11] |
| Kitten Nano FP32 | 2 | 2021 [1602, 2091] | 5154 [4018, 5196] | 0.79 [0.79, 1.02] | 260.3 [259.9, 261.5] | 7 [4, 10] |
| Kitten Nano FP32 | 3 | 1633 [1584, 2053] | 3567 [3513, 4432] | 1.29 [1.08, 1.29] | 261.4 [260.5, 261.9] | 3 [-261, 18] |
| Kitten Nano FP32 | 4 | 1595 [1582, 1651] | 3286 [3276, 3334] | 1.46 [1.45, 1.46] | 261.8 [261.7, 268.7] | 3 [0, 7] |
| Kitten Nano INT8 | 1 | 2906 [2304, 2967] | 10363 [7954, 10418] | 0.32 [0.31, 0.42] | 247.0 [247.0, 247.5] | 35 [15, 92] |
| Kitten Nano INT8 | 2 | 2886 [2300, 2945] | 8375 [6523, 8455] | 0.43 [0.43, 0.56] | 247.2 [247.1, 247.5] | 19 [8, 23] |
| Kitten Nano INT8 | 3 | 2878 [2285, 2935] | 7852 [6134, 7927] | 0.50 [0.47, 0.61] | 247.1 [246.8, 247.6] | 19 [-2, 387] |
| Kitten Nano INT8 | 4 | 2309 [2287, 2320] | 6008 [5953, 6046] | 0.64 [0.64, 0.64] | 247.3 [246.9, 253.8] | 3 [-10, 29] |
| Piper Lessac | 2 | 2955 [2937, 2999] | 4030 [4016, 4131] | 1.88 [1.75, 1.91] | 249.8 [249.1, 250.9] | -4 [-21, 8] |
| System | Auto | 695 [674, 1408] | 7720 [6024, 7808] | 1.26 [1.19, 2.76] | 150.3 [148.2, 151.3] | 1478 [505, 1587] |

Nano FP32 reached 1.46x with four threads, compared with 0.79x at the two-thread default. Micro and Nano INT8 stayed below real time even with four threads. The four-thread Kitten configurations saved a median 3 to 7 ms on a repeat. That difference includes any benefit of repeating the same words, so it cannot isolate the cost of changing speakers.

The same System voice saved a median 1,478 ms on repeats. We therefore used fresh sentences for the longer comparison. Piper used one Lessac model. Two simultaneous Piper voices would require another model and a separate memory measurement.

## Interrupted run on December 18, 2026

The [17 completed trials](player-p3-interrupted.jsonl) cover one round of all 14 configurations and three trials from the reversed second round. The session ended during the next trial. The five-round reporter rejected the incomplete set. We excluded all 17 trials from the December 19 results.

The first Kitten smoke test crashed in JNI. Sherpa tried to call `invoke([F)Ljava/lang/Integer;` on the compiled callback and raised `NoSuchMethodError`. Both engines now use the callback-free method described in [D-258](../DECISIONS.md#d-258-request-completed-sentences-from-sherpa-without-a-callback). All 17 completed trials used that change. Fourteen first-round WAVs matched their expected sample rates, channel counts and frame counts. The instrumentation checked for finite, non-silent samples and empty voice lists after neural release.

The first model transfer through `adb shell` truncated the archive. The retry used `adb exec-in` and matched SHA-256 for every transferred tar file and extracted ONNX model before inference. The production app was already installed and was never a benchmark target.

## What the tablet ran

Samsung Galaxy Tab A7 SM-T500, Android 12 API 31, build T500XXS8CXG1, AC power, 97% battery on December 19, initial battery temperature 30 degrees Celsius. The isolated full debug app uses Sherpa ONNX 1.13.8. The short run used `05609ec` on top of `1655db7`. App APK SHA-256 was `cf45f65335a581081e01e147317817e611bba897609d13a2afd1737a5d9a6974` and test APK SHA-256 was `a0fec73b538cf8ebd57f74e01f8c9d130c00fe649d1bf21d8deb414f616d85b1`. The longer run kept the same app and used the `0a7020e` test APK with SHA-256 `c0ad6109b70c9612a5fe026c2fe5c136a803d97efcbe0c40cfe3a6112082d8e8`. Debugging allows private file transfer. Release builds, other tablets and other installed Android speech providers may behave differently.

Each trial starts a fresh instrumented app process. Android's speech service and filesystem caches can stay warm. The first call starts before engine construction and ends when Player receives all PCM for "The train crossed the river at midnight." It includes voice enumeration, loading and synthesis. Load measures the native handle constructor or the wait for Android TTS initialization. Do not add load to first PCM. System TTS writes and decodes a WAV. Live playback uses a different API, so these times cannot predict when a listener first hears speech.

The short trials repeat "I heard the whistle." twice and "The lights went out." twice at speed 1. Kitten starts on speaker 0 and uses 1, 1, 0, 0 for each block. This compares a change and a repeat on the same line and speaker. Repetition always comes second, so cache effects can influence the comparison. Piper and System use one voice each. The runner reverses configuration order on even trials.

The longer trials use 48 different sentences per round. The engines read identical text within a round. Each half uses the same 24 sentence endings in the same order with different names. Across five rounds each engine gets 240 distinct warm sentences. Each Kitten speaker reads the same set of endings in each half. This preserves the speaker schedule while avoiding exact sentence repeats. The initial train sentence stays the same and is excluded from warm throughput.

Warm throughput divides total generated duration by the sum of warm synthesis times within each trial. Validation, sample export and ADB are outside those timers. The in-process sampler reads PSS about every 100 ms and can miss short peaks. PSS includes native allocations and excludes the separate Android speech service. After-release PSS is immediate and cannot establish a leak. Thermal status comes from Android at the beginning and end of each trial. A zero means Android reported no thermal pressure.

## Model provenance

Verify these [Sherpa release assets](https://github.com/k2-fsa/sherpa-onnx/releases/tag/tts-models) against the GitHub release digests before extraction. Keep each pack's files directly inside the named directory. The benchmark ships no models.

| Directory | Archive | SHA-256 |
| --- | --- | --- |
| nano-int8 | kitten-nano-en-v0_8-int8.tar.bz2 | `6fa5be852612ce761094ba74ee6123b4fc4acfefa79bf64dc63acae4a83af2fd` |
| nano-fp32 | kitten-nano-en-v0_8-fp32.tar.bz2 | `16092117bfe591ddcd58d078e1454603b8e1caea46f85653b2c2efae76bd883e` |
| micro | kitten-micro-en-v0_8.tar.bz2 | `85faaea7511ca9d1d2f251fed0a4553bdf0d1ee046102fa60ddd8046c751f76f` |
| piper | vits-piper-en_US-lessac-medium.tar.bz2 | `9e3febfacf0abf4270172d2958bcec246032b7e88efc2720840cc80c93de334e` |

The [Nano INT8](https://huggingface.co/KittenML/kitten-tts-nano-0.8-int8), [Nano FP32](https://huggingface.co/KittenML/kitten-tts-nano-0.8-fp32) and [Micro](https://huggingface.co/KittenML/kitten-tts-micro-0.8) model cards and bundled licenses specify Apache 2.0. The packs include [eSpeak NG](https://github.com/espeak-ng/espeak-ng) data. Keep the [full flavor licensing requirements](../08-Licenses.md). The [Lessac model card](https://huggingface.co/rhasspy/piper-voices/blob/main/en/en_US/lessac/medium/MODEL_CARD) links to a [research license for the training materials](https://www.cstr.ed.ac.uk/projects/blizzard/2013/lessac_blizzard2013/license.html). We have no separate confirmation of model redistribution rights. Keep Lessac local to the benchmark.

## Verification

On December 19, `powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts/verify.ps1 player` passed after the interrupted first run. All 17 Python driver tests passed. The JVM suites passed 1,879 core and 1,908 full tests, including absent packs and release. The three skipped JNI tests in each flavor passed separately, including a fresh run with `--rerun-tasks`. Core and full release builds used the debug signing fallback. Both license scans and manifest checks passed. Each flavor reported 65 lint warnings and zero errors. The isolated build also passed lint on a separate rerun after an earlier lint invocation overlapped compilation. The general UI smoke test requires a dedicated emulator and was skipped. No Tab E measurements are available.

```powershell
Push-Location player
$dll = (Resolve-Path build/host-audio).Path
.\gradlew.bat "-PauloudHostAudio=$dll" :app:testCoreDebugUnitTest --tests '*NativeSentenceTest' :app:testFullDebugUnitTest --tests '*NativeSentenceTest'
Pop-Location
$files = (Get-ChildItem player/tools/*voice_report.py,player/tools/*voice_benchmark.py).FullName
scribe/.venv/Scripts/ruff.exe check $files
scribe/.venv/Scripts/ruff.exe format --check $files
git diff --check 1655db7
```

Ruff and the diff check passed. Kotlin formatting was reviewed against adjacent engine and instrumentation files. All 85 instrumentation logs reported success. The 17 WAVs had valid mono PCM16 data. Installed APKs and models matched their expected hashes. After the last trial both isolated packages were removed and the production Player remained installed.

## Reproduce

From the repository root with an approved device, set `$serial` and check that both isolated package IDs are absent. Stop if either is already installed.

```powershell
$pkg = 'app.auloud.player.voicesbench'
adb -s $serial shell pm list packages $pkg
Push-Location player
.\gradlew.bat -PauloudVoiceBenchmark :app:assembleFullDebug :app:assembleFullDebugAndroidTest :app:lintFullDebug
Pop-Location
adb -s $serial install -t player/app/build/outputs/apk/full/debug/app-full-debug.apk
adb -s $serial install -t player/app/build/outputs/apk/androidTest/full/debug/app-full-debug-androidTest.apk
```

Stage the four verified directories in the test app's private `files/voices` directory. Windows PowerShell can alter binary pipelines. The following example runs from a directory containing the four extracted folders. Use Python 3 with the device serial in `ANDROID_SERIAL`.

```python
import hashlib
import subprocess
import tarfile
from io import BytesIO

pkg = "app.auloud.player.voicesbench"
shell = ["adb", "shell", "run-as", pkg]
subprocess.run(shell + ["mkdir", "-p", "files"], check=True)
for name in ("nano-int8", "micro", "nano-fp32", "piper"):
    stream = BytesIO()
    with tarfile.open(fileobj=stream, mode="w", format=tarfile.GNU_FORMAT) as tar:
        tar.add(name, arcname="files/voices/" + name)
    data = stream.getvalue()
    subprocess.run(["adb", "exec-in", "run-as", pkg, "sh", "-c", "cat > files/pack.tar"],
                   input=data, check=True)
    digest = subprocess.check_output(shell + ["sha256sum", "files/pack.tar"]).split()[0]
    if digest.decode() != hashlib.sha256(data).hexdigest():
        raise ValueError(f"Transfer failed for {name}")
    subprocess.run(shell + ["tar", "-xf", "files/pack.tar"], check=True)
```

Run from the repository root. Use fresh output directories. Each includes the instrumentation logs and the first sentence as a mono WAV for each configuration. Check the words, pauses, pronunciation and artifacts by ear before choosing a voice.

```powershell
python player/tools/voice_benchmark.py --serial $serial --out logs/p3/complete
python player/tools/voice_report.py logs/p3/complete/trials.jsonl --trials 5
python player/tools/voice_benchmark.py --serial $serial --out logs/p3/sustained --varied --config system-0 --config piper-2 --config nano-fp32-4
python player/tools/voice_report.py logs/p3/sustained/trials.jsonl --trials 5
```

To reproduce the summaries without a device, pass the linked JSONL files to `voice_report.py` with `--trials 5`. The reporter checks trial counts for the configurations present. Check that the short report has all 14 groups and the longer report has all three.

After collecting the results, remove only the two packages installed for the test.

```powershell
adb -s $serial uninstall "$pkg.test"
adb -s $serial uninstall $pkg
adb -s $serial shell pm list packages app.auloud.player
```
