# P15 bundle size, transfer and playback

[Issue 81](https://github.com/Zyxavy/Auloud/issues/81) compares two independent ways to reduce a transfer. Scribe can encode the audio at a lower bitrate or leave out the original book. See the [CLI examples](../../README.md#make-a-smaller-bundle), [bundle spec](../03-BundleSpec.md) and [D-268](../DECISIONS.md#d-268-opt-in-pc-exports-use-bundle-version-13).

| Scribe build options | Chapter audio | Original | Bundle version |
| --- | --- | --- | --- |
| Default or `--codec mp3` | 64 kbps MP3 | Included | 1.1 full, 1.2 range |
| `--codec opus` | 32 kbps Ogg Opus | Included | 1.3 |
| `--omit-source` | 64 kbps MP3 | Omitted | 1.3 |
| `--codec opus --omit-source` | 32 kbps Ogg Opus | Omitted | 1.3 |

Use a Player that reads 1.3 for the last three cases. A Player that reads 2.0 may still reject 1.3. Version 2.0 keeps its on-device rendering states and reserved `narrator` and `dialogue` speakers. PC exports retain named speakers, sentence times and the book ID for the same source and selection. A range keeps its own ID and consecutive bundle indices. For example, source chapters 3 and 4 become chapters 1 and 2 with `source_index` values 3 and 4.

Omission keeps `source.sha256` and sets `source.omitted` to true. The bundle has no `source.file` or `source/` directory. Player cannot verify the original bytes or open Original PDF and EPUB views. Synchronized text remains available. Scribe still needs the source at build time.

Scribe runs FFmpeg with `libopus` to write mono `.ogg` chapters with 20 ms constant bitrate frames. Opus uses a 48 kHz decoded clock. Playable duration in milliseconds is the last granule position minus pre-skip, divided by 48. Live preview requires MP3. Opus at 24 kbps and AAC-LC at 32 kbps are benchmark candidates only.

## Host results

Opus reduced the 30-minute chapter's audio file by **49.038%**, short of the 50% goal. The comparison counts the complete files, including container overhead. The illustrated EPUB alone weighed 12,647,655 bytes. Keeping it reduced the savings on the whole ZIP to 26.025%. Omitting it and switching codecs saved 72.636% against the default export.

Sizes were identical across [five alternating pairs](scribe-p15-host.json). Both source policies used the same encoded audio in each pair.

| Codec | Original | Audio bytes | Stored ZIP bytes | ZIP reduction vs default |
| --- | --- | ---: | ---: | ---: |
| MP3 | Included | 14,400,620 | 27,134,735 | 0% |
| MP3 | Omitted | 14,400,620 | 14,486,961 | 46.611% |
| Opus | Included | 7,338,843 | 20,072,959 | 26.025% |
| Opus | Omitted | 7,338,843 | 7,425,185 | 72.636% |

All ten probes reported 1,800,000 ms. For both codecs, the worst absolute onset error across 31 markers per linear decode was two samples at 24 kHz, or 0.083 ms.

The host ran Windows 11 build 26300, Python 3.13.18, kokoro-onnx 0.6.1 and FFmpeg 9.0.2. Each cell shows median seconds [minimum, maximum] across five runs. Other verification jobs ran concurrently. Encoding took the most time for both codecs, but the wide ranges and lack of an isolated profile make the speed comparison inconclusive.

| Stage | MP3 | Opus |
| --- | ---: | ---: |
| Encode | 16.534 [13.133, 81.967] | 97.561 [89.328, 309.451] |
| Probe | 2.430 [0.832, 6.995] | 8.025 [6.900, 22.739] |
| Publish, source included | 2.291 [0.991, 9.260] | 10.123 [7.090, 29.590] |
| Validate again, source included | 1.793 [0.965, 9.170] | 8.835 [6.820, 24.737] |
| Create ZIP, source included | 0.235 [0.128, 1.055] | 0.174 [0.165, 0.508] |
| Publish, source omitted | 2.701 [2.104, 9.549] | 10.924 [6.801, 20.651] |
| Validate again, source omitted | 2.254 [1.459, 7.448] | 7.408 [6.742, 28.924] |
| Create ZIP, source omitted | 0.131 [0.120, 0.449] | 0.080 [0.070, 0.313] |

The benchmark wrapper's exit status was unavailable. Independent checks of all ten report rows and the final audio file hashes passed.

## Blind listening comparison

One listener heard no noticeable difference across the three 30-second samples. The local key in `logs/p15/listening/key.json` identifies A as 64 kbps MP3, B as 32 kbps Opus, and C as 24 kbps Opus. The comparison excluded AAC.

## Player verification

Gradle reported `BUILD SUCCESSFUL` in `logs/p15/player.log`. The verification wrapper recorded no exit code. The user chose to skip the rerun. The optional emulator UI checks did not run.

## Reproduce the host comparison

Use the [Scribe setup](../../README.md) with Kokoro models in `scribe/models`, FFmpeg with `libopus` and `ffprobe` on PATH. Run in PowerShell at the repository root.

```powershell
Push-Location scribe
uv run python dev/bench_p15.py
Pop-Location
```

The [host script](../../scribe/dev/bench_p15.py) uses one 30-minute, 24 kHz PCM chapter with two voices and a generated illustrated EPUB. Five pairs alternate codec order. Each encode supplies both source policies. In `logs/p15/host.json`, compare audio bytes by codec and stored ZIP bytes by codec and policy. The savings from omission depend on the original file size.

Compare encoding, probing, publication, repeat validation and ZIP creation separately. Publication includes mandatory validation. Fixture synthesis, archive checks and listening samples fall outside the timings. The script checks identity, voices, timings and source contents in the archives. It decodes each full chapter and checks the marker edges within 50 ms. This measures linear decoding only.

For a blind listening comparison, play `logs/p15/listening/A.wav`, `B.wav` and `C.wav` at the same volume on the same headphones. Record intelligibility, consonant distortion and any preference for each voice before opening `key.json`. Compare both Opus rates with MP3. Generating the clips gives no listening verdict.

## Reproduce the isolated Android trials

Use an approved test device with USB debugging. Set `$serial` to its entry in `adb devices`. Connect the PC and tablet to the same private Wi-Fi network. Run from the repository root after the host comparison. The isolated Core debug app and its test APK use the `.packbench` suffix. The uppercase `-R` prevents replacement. Stop if either package already exists.

```powershell
Push-Location player
.\gradlew.bat -PauloudPackageTrial=tables :app:assembleCoreDebug :app:assembleCoreDebugAndroidTest
if ($LASTEXITCODE) { throw 'Build failed' }
$pkg = 'app.auloud.player.packbench'
$runner = "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
$installed = @()
adb -s $serial install -R -t app/build/outputs/apk/core/debug/app-core-debug.apk
if ($LASTEXITCODE) { throw 'Core install failed' }
$installed += $pkg
adb -s $serial install -R -t app/build/outputs/apk/androidTest/core/debug/app-core-debug-androidTest.apk
if ($LASTEXITCODE) { throw 'Test install failed' }
$installed = @("$pkg.test", $pkg)
```

Stage both chapters in private app storage. Python sends the original bytes through ADB and checks the readback. Keep the PowerShell session open for cleanup.

```powershell
adb -s $serial shell run-as $pkg mkdir -p files/p15
@'
import pathlib, subprocess, sys
adb = ['adb', '-s', sys.argv[1]]
app = ['run-as', sys.argv[2]]
for name in ('chapter.mp3', 'chapter.ogg'):
    data = (pathlib.Path('../logs/p15') / name).read_bytes()
    path = 'files/p15/' + name
    subprocess.run([*adb, 'exec-in', *app, 'sh', '-c', 'cat > ' + path], input=data, check=True)
    if subprocess.check_output([*adb, 'exec-out', *app, 'cat', path]) != data:
        raise SystemExit('Readback mismatch for ' + name)
'@ | python - $serial $pkg
if ($LASTEXITCODE) { throw 'Audio staging failed' }
python tools/p15_transfer.py --serial $serial
adb -s $serial shell am instrument -w -e class app.auloud.player.P15AacTest $runner
adb -s $serial shell am instrument -w -e class app.auloud.player.P15SeekTest $runner
adb -s $serial logcat -d -s P15Seek:I
```

Save each device's output and `logs/p15/wifi.json` before repeating. Record model, Android version and build. The [transfer driver](../../player/tools/p15_transfer.py) uses a temporary pairing code and 32 KiB sends. It separates two warmups from five rounds of all four ZIPs. Each import uses a temporary library and removes the trial book before the next upload. Compare client time through the HTTP response. The send and receiver intervals overlap. Report receipt and Room registration separately without adding them to client time.

The [AAC test](../../player/app/src/packageDevice/java/app/auloud/player/P15AacTest.kt) alternates 64 and 32 kbps targets across five pairs. Compare M4A bytes, encode time and track duration against 8.192 seconds of synthetic audio. The test checks mono 24 kHz audio and a maximum duration error of 50 ms. Speech quality needs a separate listening test.

## Tab A7 AAC-LC results

On the Galaxy Tab A7 (SM-T500), the 32 kbps target reduced M4A size by 48.89% across [five alternating pairs](scribe-p15-aac.txt). All ten tracks matched the 8.192-second synthetic input exactly. File size stayed constant at each target.

| Target | M4A bytes | Median encode time (s) | Range (s) |
| --- | ---: | ---: | ---: |
| 64 kbps | 67,070 | 4.879 | 4.779 to 5.251 |
| 32 kbps | 34,280 | 4.779 | 4.265 to 4.876 |

The timing ranges overlap. The 32 kbps setting remains benchmark-only pending listening tests with speech.

## Initial Tab A7 playback results

On the Galaxy Tab A7 (SM-T500, Android 12, API 31), MP3 passed all 150 [initial seeks](scribe-p15-seek-initial.txt). Opus failed the 50 ms check on all 150 attempts. Its first presentation timestamps matched the targets, but the detector found no qualifying marker in the first 200 ms of decoded audio. Those readings cannot establish the size or direction of any seek error or whether the audio was silent.

| Codec | Seeks passed | Missing markers | Largest absolute marker error | Largest absolute first timestamp error |
| --- | ---: | ---: | ---: | ---: |
| MP3 | 150/150 | 0 | 24.042 ms | 25.958 ms |
| Opus | 0/150 | 150 | Unknown | 0 ms |

The [Opus diagnostic](scribe-p15-diagnostic.txt) grouped decoded samples into 10 ms bins. At file start, the tone exceeded the amplitude threshold in the first ten bins. Exact requests at 1:00, 15:00 and 29:54 produced tone above threshold in only the first three bins. Each yielded 956 samples above threshold, just below the detector's minimum of 960 at 48 kHz. Requesting playback 80 ms earlier restored the tone across 11 bins. First presentation timestamps matched the requested positions in all 13 readings. This diagnostic did not establish a pass against the 50 ms seek requirement.

Each codec passed all five [short screen-off checks](scribe-p15-screen.jsonl). Playback position advanced within the 500 ms tolerance and never moved backward on wake.

| Codec | Median screen-off time | Range | Largest absolute progress error |
| --- | ---: | ---: | ---: |
| MP3 | 10,024 ms | 10,023 to 10,029 ms | 24 ms |
| Opus | 10,024 ms | 10,017 to 10,032 ms | 32 ms |

The first tap run timed out because simulated storage reported the chapter file missing. After correcting the fixture, `P15TapTest` passed all three Opus targets at 1:00, 15:00 and 29:54. The synthetic reader checked playback position and the active sentence after each jump. It bypassed library import and did not measure decoded audio accuracy. The tablet had no Wi-Fi address for the transfer trial.

## Final Tab A7 playback results

[OpusRenderersFactory](../../player/app/src/main/java/app/auloud/player/playback/OpusRenderersFactory.kt) sets the decoder's 80 ms seek pre-roll (`csd-2`) to zero. Ogg seeks already start at the target packet. This avoids discarding another 80 ms while retaining the original stream-start pre-skip (`csd-1`). The requested timestamps and bundle timings stay unchanged.

The adjustment requires mono 48 kHz Opus, an `OpusHead` header and the 80 ms pre-roll value. It skips explicitly labeled non-Ogg containers. Media3 1.5.1 leaves the Ogg container type unset, so an unlabeled stream with the same profile also receives the adjustment.

Both the decoder configuration test and the [30-minute seek trial](scribe-p15-seek-final.txt) passed on the Tab A7. All 300 seeks met the 50 ms limit across five alternating pairs.

| Codec | Seeks passed | Missing markers | Largest absolute marker error | Largest absolute first timestamp error |
| --- | ---: | ---: | ---: | ---: |
| MP3 | 150/150 | 0 | 24.042 ms | 25.958 ms |
| Opus | 150/150 | 0 | 6.375 ms | 0 ms |

All ten [screen-off trials](scribe-p15-screen-final.jsonl) passed. These short intervals measure playback progress and wake behavior. They cannot establish audible continuity or endurance.

| Codec | Median screen-off time | Range | Largest absolute progress error |
| --- | ---: | ---: | ---: |
| MP3 | 10,025 ms | 10,021 to 10,027 ms | 40 ms |
| Opus | 10,025 ms | 10,023 to 10,029 ms | 13 ms |

The synthetic Opus tap test passed again at all three targets. The final instrumentation log recorded the overall pass only. It provides no per-tap latency measurements. The AAC results above come from the earlier run.

The final run checked both staged files against their host hashes, removed both isolated packages and confirmed the regular Player installation was unchanged. The tablet had no private IPv4 address on `wlan0`, so Wi-Fi transfer and import times remain open. Tab E checks remain open.

## What counts as a seek check

The [Media3 test](../../player/app/src/packageDevice/java/app/auloud/player/P15SeekTest.kt) anchors timestamps at playback start. It seeks to each minute through minute 29 and to 29:54 across five alternating pairs. For every target, check the first presentation timestamp and the end of the 100 ms tone in decoded audio. Both errors must be within 50 ms. A missing marker fails. Report the worst absolute error and misses for each codec. The test measures where playback lands. Tap latency requires a separate observation.

## Check taps and screen-off playback on Tab A7

Both tests require the SM-T500. Unlock the tablet and leave it untouched. The screen test sends sleep and wake key events. Save the instrumentation output and the current run's log lines.

```powershell
adb -s $serial shell am instrument -w -e class app.auloud.player.P15TapTest $runner
adb -s $serial logcat -d -s P15Tap:I
adb -s $serial shell am instrument -w -e class app.auloud.player.P15ScreenTest $runner
```

The [tap test](../../player/app/src/packageDevice/java/app/auloud/player/P15TapTest.kt) mounts the reader with four synthetic sentences and a dedicated ExoPlayer playing the staged Opus chapter. It taps the sentences at 1:00, 15:00 and 29:54 and confirms **Jump** each time. Playback must advance to 100 through 3,000 ms past the target with the expected sentence ID active. This checks tap handling and reader state. It bypasses library import and cannot establish 50 ms audio accuracy or audible agreement with the text.

The [screen test](../../player/app/src/packageDevice/java/app/auloud/player/P15ScreenTest.kt) drives the playback service through a MediaController. It alternates MP3 and Opus order across five pairs. For each codec, inspect five `P15_SCREEN` rows of about ten seconds each. The test checks once per second that playback continues and the screen stays off. Position must advance within 500 ms of actual elapsed time. Playback must continue after wake with no backward jump. These short checks cannot establish uninterrupted audio, battery life or long-session reliability.

On both tablets, also import the book into the isolated app. Tap early, middle and late sentences and compare the spoken line with the highlight. Listen with the screen off and check position after waking. Record observations separately.

## Clean up the isolated install

After saving the evidence, use the same session and serial. With approval to remove the trial data, uninstall only packages installed in this run. This also removes the staged audio. If setup stopped early, run the cleanup only if `$installed` was initialized for this run.

```powershell
foreach ($package in $installed) {
    adb -s $serial uninstall $package
}
Pop-Location
```
