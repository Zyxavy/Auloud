# P3. Which voices can keep up with narration?

[Issue 68](https://github.com/Zyxavy/Auloud/issues/68) uses 1.5 seconds of generated audio per second of synthesis as a screening threshold at normal speed. The extra half second gives the next sentence time to arrive. This test leaves Player's live voice selection and queue unchanged.

## Interrupted run on December 18, 2026

The [17 completed trials](player-p3-interrupted.jsonl) cover one round of all 14 configurations and three trials from the reversed second round. The session ended during the next trial. The five-round reporter rejected the incomplete set. No configuration has five paired measurements or a sustained result here. Keep live playback unchanged. Listening quality remains open.

The first Kitten smoke test crashed in JNI. Sherpa tried to call `invoke([F)Ljava/lang/Integer;` on the compiled callback and raised `NoSuchMethodError`. Both engines now use the callback-free method described in [D-258](../DECISIONS.md#d-258-request-completed-sentences-from-sherpa-without-a-callback). All 17 completed trials used that change. Fourteen first-round WAVs matched their expected sample rates, channel counts and frame counts. The instrumentation checked for finite, non-silent samples and empty voice lists after neural release.

The first model transfer through `adb shell` truncated the archive. The retry used `adb exec-in` and matched SHA-256 for every transferred tar file and extracted ONNX model before inference. The production app was already installed and was never a benchmark target.

## What the tablet ran

Samsung Galaxy Tab A7 SM-T500, Android 12 API 31, build T500XXS8CXG1, AC power, 100% battery, initial battery temperature 30 ?C. The isolated full debug app uses Sherpa ONNX 1.13.8. The build used the changes in `05609ec` on top of `1655db7`. App APK SHA-256 was `cf45f65335a581081e01e147317817e611bba897609d13a2afd1737a5d9a6974` and test APK SHA-256 was `a0fec73b538cf8ebd57f74e01f8c9d130c00fe649d1bf21d8deb414f616d85b1`. Debugging allows private file transfer. Release builds, other tablets and other installed Android speech providers may behave differently.

Each trial starts a fresh instrumented app process. Android's speech service and filesystem caches can stay warm. The first call starts before engine construction and ends when Player receives all PCM for ?The train crossed the river at midnight.? It includes voice enumeration, loading and synthesis. Load measures the native handle constructor or the wait for Android TTS initialization. Do not add load to first PCM. System TTS writes and decodes a WAV. Live playback uses a different API, so these times cannot predict when a listener first hears speech.

The warm calls repeat ?I heard the whistle.? twice and ?The lights went out.? twice at speed 1. Kitten starts on speaker 0 and uses 1, 1, 0, 0 for each block. This compares a change and a repeat on the same line and speaker. Repetition always comes second, so cache effects can influence the comparison. Piper and System use one voice each. The runner reverses configuration order on even trials.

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

On December 19, `powershell.exe -NoProfile -ExecutionPolicy Bypass -File scripts/verify.ps1 player` passed after the interrupted first run. All 15 Python driver tests passed. The JVM suites passed 1,879 core and 1,908 full tests, including absent packs and release. The three skipped JNI tests in each flavor passed separately with the command below. Core and full release builds used the debug signing fallback. Both license scans and manifest checks passed. Each flavor reported 65 lint warnings and zero errors. The isolated build also passed lint on a separate rerun after an earlier lint invocation overlapped compilation. The general UI smoke test requires a dedicated emulator and was skipped. No Tab E measurements are available.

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

Ruff and the diff check passed. Kotlin formatting was reviewed against adjacent engine and instrumentation files. ADB could no longer see the tablet when work resumed. Check for the two test packages before the next run and finish cleanup on that device.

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
for name in ("nano-int8", "micro", "nano-fp32", "piper"):
    stream = BytesIO()
    with tarfile.open(fileobj=stream, mode="w", format=tarfile.GNU_FORMAT) as tar:
        tar.add(name, arcname="files/voices/" + name)
    data = stream.getvalue()
    subprocess.run(["adb", "exec-in", "run-as", pkg, "sh", "-c", "cat > files/pack.tar"],
                   input=data, check=True)
    shell = ["adb", "shell", "run-as", pkg]
    digest = subprocess.check_output(shell + ["sha256sum", "files/pack.tar"]).split()[0]
    if digest.decode() != hashlib.sha256(data).hexdigest():
        raise ValueError(f"Transfer failed for {name}")
    subprocess.run(shell + ["tar", "-xf", "files/pack.tar"], check=True)
```

Run from the repository root. Use fresh output directories. Each includes the instrumentation logs and the first sentence as a mono WAV for each configuration. Check the words, pauses, pronunciation and artifacts by ear before choosing a voice.

```powershell
python player/tools/voice_benchmark.py --serial $serial --out logs/p3/sweep
python player/tools/voice_report.py logs/p3/sweep/trials.jsonl --trials 5
```

For sustained runs, repeat the same two commands with a new output path. Add `--repeats 12` to the benchmark for 48 warm sentences per trial. Select configurations with repeated `--config` arguments, for example `--config system-0 --config piper-2 --config nano-fp32-4`. Only compare halves with equal passages, which requires an even repeat count.

After collecting the results, remove only the two packages installed for the test.

```powershell
adb -s $serial uninstall "$pkg.test"
adb -s $serial uninstall $pkg
adb -s $serial shell pm list packages app.auloud.player
```
