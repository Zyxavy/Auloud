# P9 release packaging, startup and transfers

[Issue 74](https://github.com/Zyxavy/Auloud/issues/74) compares isolated Player builds from the same source. The APKs have the suffix `.packbench` and use release shrinking and the debug signing fallback. Trial flags do not change the production package name. No codecs, model packs, permissions, or dependencies were added.

## APK contents

[Checksums and unrounded byte counts](player-p9-apks.json) cover all seven isolated releases. Each flavor has byte-identical DEX across its variants. Core has identical remaining ZIP contents after the five removals. Full's two generated profile files also differ by five bytes each. The actual savings include alignment and signing effects. These isolated builds predate the final 32 KiB receiver selection. All startup variants use the original 8 KiB setting.

| Configuration | Core bytes | Full bytes |
| --- | ---: | ---: |
| Original dual ABI | 10,879,835 | 65,270,767 |
| Without five tables | 6,740,898 | 61,131,830 |
| Compressed native libraries | | 33,928,303 |
| ARM64 only | | 42,938,443 |
| ARM32 only | | 33,288,785 |

## What the tests measure

The original Core and Full release APKs contained five BouncyCastle Picnic and SIKE resource tables from PDFBox's dependencies. The experiment omits only these five paths. The provider and its other resources stay packaged. The compressed and single-ABI experiments each start from the original dual-ABI configuration with the tables present, so each comparison changes one packaging choice.

The startup tool checks APK hashes, stops the app, requests verification or profile-guided compilation, and checks the actual compiler state. Android reports cold launch after a forced stop and warm activity recreation in the same process. Both open the library after onboarding. These timings exclude first install, opening a specific book, and first speech. PSS is a snapshot after warm launch. A separate platform instrumentation probe reads the app's installed code size, including compiled code, with [StorageStats](https://developer.android.com/reference/android/app/usage/StorageStats#getAppBytes()). Data and cache sizes are recorded separately. They accumulate across in-place installs and cannot be compared by variant. Test code lives in another APK.

On the Tab A7, Android refused `cmd package compile --reset` because clearing profile data requires system privileges. The final tool forces the requested compilation mode and checks the reported status. Existing device profiles may contribute to profile-guided results. The experiment cannot isolate the bundled profile's effect. The focus guard also rejected a preliminary run covered by the notification shade. The host session stopped after seven accepted trials and installs timed out after trials 19 and 24. In each case we kept completed rows and resumed at the first missing condition. The first seven and later measurements were separated by nearly three hours. Retain the outliers and interpret launch times cautiously.

Both flavors already package a Baseline Profile. The merged release rule files contained no rules for `app/auloud/player/`. Library code can still benefit, but the existing profile does not directly select Player's launch, reader or speech methods. The [P1](player-baseline.md) reopen and first-callback measurements cover different boundaries. They cannot demonstrate a profile improvement. A future custom profile needs a representative book-open and listening journey, followed by paired release tests.

## Tab A7 release measurements

The [raw launch and storage records](player-p9-launch.jsonl) cover all 40 trials in five alternating rounds. After trial 24 we removed and reinstalled the isolated packages, resetting their local data. During the last round we declined one optional Play Protect upload. Play Protect stayed enabled. All rows passed the installed APK hash, launch state, process and compiler checks. The table gives medians and ranges across five observations per build. Interruptions and the data reset limit comparisons of startup and memory.

| Build | Installed app MiB | Cold ms | Warm ms | Warm PSS MiB |
| --- | ---: | ---: | ---: | ---: |
| base-core | 19.8 (19.8 to 19.8) | 535.0 (529.0 to 1110.0) | 238.0 (222.0 to 403.0) | 43.6 (43.4 to 44.3) |
| tables-core | 15.8 (15.8 to 15.8) | 561.0 (548.0 to 1538.0) | 244.0 (221.0 to 469.0) | 43.7 (43.3 to 44.3) |
| base-full | 72.0 (71.9 to 72.0) | 563.0 (532.0 to 810.0) | 234.0 (217.0 to 262.0) | 44.2 (42.5 to 44.5) |
| profile | 76.9 (76.8 to 77.3) | 444.0 (404.0 to 562.0) | 152.0 (134.0 to 182.0) | 46.4 (42.2 to 47.0) |
| tables-full | 68.0 (68.0 to 68.0) | 584.0 (564.0 to 671.0) | 233.0 (223.0 to 281.0) | 43.5 (39.3 to 44.4) |
| compressed-full | 72.5 (72.5 to 72.5) | 589.0 (544.0 to 2081.0) | 236.0 (223.0 to 475.0) | 42.7 (39.3 to 44.6) |
| arm64-full | 50.6 (50.6 to 50.6) | 658.0 (552.0 to 1285.0) | 227.0 (209.0 to 486.0) | 43.4 (40.0 to 60.6) |
| arm32-full | 41.4 (41.4 to 41.4) | 862.0 (387.0 to 1320.0) | 258.0 (188.0 to 295.0) | 71.7 (63.2 to 72.2) |

The resource exclusion saves roughly 4 MiB in installed app bytes in both flavors. Native compression reduced the download but slightly increased installed code size on this device. Single-ABI APKs saved storage but would require choosing the right architecture at distribution time. Keep both architectures and uncompressed native libraries. Profile-guided compilation increased code storage. The measurements cannot establish an app-specific Baseline Profile benefit.

## PDF compatibility

The three two-page synthetic PDFs use the same text and page geometry. The plain and owner-encrypted copies open without a user password. The third requires a password. The supported behavior is a refusal for that file. On-device tests check page count, title, author, extracted text, chapter creation and the password exception. They also check black and white pixels in a rendered page of the plain file. The release file-picker journey imports both readable files and checks the refusal. The old refusal incorrectly called the file a corrupt EPUB. The new headline explains the password requirement and retains the diagnostic.

The Pixel 8 emulator uses Android 15, API 35. Its ProfileInstaller broadcast returned code 3 (`RESULT_UNSUPPORTED_ART_VERSION`). That session supplies compatibility evidence only. The first attempt to run AndroidJUnitRunner against a minified target failed because the runner expected Kotlin runtime classes that R8 removed. The final footprint probe uses the Android platform directly. This preserves release shrinking. An earlier APK pair had different DEX contents because source changed between builds. The final matrix discards that pair.

## Transfer method

Each run uses a deterministic ZIP containing the repository's valid bundle fixture with two 4 MiB synthetic audio placeholders. The files exercise storage, checksum and import paths. They are never played. Each path starts with one 8 KiB warm-up. Raw files retain it separately from the timed rounds. Five rounds alternate 8, 32, 64 and 128 KiB in forward and reverse order. Every import must create a fresh book and remove it before the next trial.

- The local test reads a pre-staged copy from app-private cache. It changes receiver buffers and records SHA-256, guarded unpacking, manifest and source validation, then installation including the Room write. Total receipt is the sum of those stages. A single copy buffer is reused across entries.
- The network test changes only the host send chunk size. The original receiver uses 8 KiB throughout the USB and first Wi-Fi sweeps. The final Wi-Fi sweep uses 32 KiB throughout. Send time ends at the final client write. Total time ends at the validated response. Total minus receiver time includes multipart staging, transport and response overhead. Room registration is part of receiver time. PSS is sampled after each import and can miss short peaks.
- The [emulator control](player-p9-emulator.json) uses an ADB tunnel. It does not measure Wi-Fi. A first immediate retry could reach the single-connection test server before the previous socket closed. Trials now allow 300 ms between requests outside the timer.

## Tab A7 transfer results

The SM-T500 running Android 12 (API 31) passed all three PDF instrumentation cases with each configuration. The [first transfer run](player-p9-usb.json) used a debug build with the five resources excluded. The ZIP contained 8,390,810 bytes. The following tables report medians and ranges over five trials. Each column is summarized independently.

| Local buffer KiB | Hash ms | Unpack ms | Validate ms | Register ms | Total ms | PSS MiB |
| --- | --- | --- | --- | --- | --- | --- |
| 8 | 34.0 (27.8 to 44.4) | 61.3 (58.8 to 63.5) | 10.2 (8.9 to 10.4) | 10.5 (9.8 to 14.2) | 117.5 (111.7 to 126.7) | 121.3 (119.6 to 124.3) |
| 32 | 23.3 (23.1 to 28.8) | 29.9 (28.7 to 32.6) | 10.2 (9.2 to 10.4) | 11.2 (10.4 to 14.1) | 74.6 (73.1 to 82.2) | 121.6 (120.0 to 124.6) |
| 64 | 24.4 (20.0 to 25.5) | 26.3 (23.9 to 26.7) | 10.1 (9.7 to 11.4) | 11.0 (10.5 to 13.4) | 72.3 (64.2 to 74.4) | 122.0 (120.3 to 125.0) |
| 128 | 20.8 (20.1 to 24.0) | 23.2 (22.2 to 23.4) | 10.0 (9.6 to 11.1) | 10.6 (7.2 to 12.8) | 64.6 (62.8 to 70.6) | 122.6 (120.1 to 125.6) |

| USB sender KiB | Write ms | Total ms | Receipt ms | Room ms | Effective MiB/s | PSS MiB |
| --- | --- | --- | --- | --- | --- | --- |
| 8 | 303.0 (289.3 to 396.2) | 536.4 (517.0 to 628.8) | 102.5 (97.9 to 105.1) | 6.6 (6.1 to 9.5) | 18.3 (15.3 to 19.3) | 163.1 (143.9 to 177.5) |
| 32 | 287.5 (255.5 to 308.3) | 515.8 (492.0 to 576.5) | 101.4 (97.4 to 121.9) | 7.8 (5.2 to 17.2) | 19.2 (17.6 to 20.5) | 160.9 (144.4 to 175.6) |
| 64 | 265.0 (251.2 to 281.1) | 513.6 (508.1 to 521.3) | 103.3 (101.8 to 106.3) | 9.2 (6.7 to 10.4) | 19.6 (19.1 to 19.8) | 152.6 (127.9 to 177.7) |
| 128 | 251.0 (234.5 to 275.5) | 503.6 (485.4 to 511.4) | 102.3 (101.6 to 109.8) | 9.4 (5.4 to 12.2) | 20.0 (19.8 to 20.9) | 136.1 (127.8 to 169.0) |

A [second run](player-p9-repeat.json) repeated the same work. The 8, 32, 64 and 128 KiB local medians were 117.4, 81.7, 66.3 and 65.3 ms. The 32 KiB buffer beat 8 KiB in all ten pairs across the two runs. The two median reductions were about 36% and 30%. Most of the difference came from unpacking. The larger buffers also helped, but 128 KiB requires four times the space per input, output and copy buffer compared with 32 KiB. Output buffering is allocated per extracted file. The default is now 32 KiB for bundle hash and extraction only. This balances the repeatable improvement with allocation cost on books with many entries. Voice-pack verification keeps the previous 8 KiB default.

The [private Wi-Fi run](player-p9-wifi.json) used the same synthetic bundle and the same original receiver build. Sender sizes are Python HTTP write sizes. They do not control packet sizes or NanoHTTPD's own staging buffers.

| Wi-Fi sender KiB | Write ms | Total ms | Receipt ms | Room ms | Effective MiB/s | PSS MiB |
| --- | --- | --- | --- | --- | --- | --- |
| 8 | 973.4 (834.9 to 1,274.3) | 1,266.3 (1,165.7 to 1,541.3) | 134.4 (125.3 to 220.9) | 7.7 (5.2 to 9.4) | 7.1 (5.7 to 8.2) | 137.3 (129.0 to 178.7) |
| 32 | 758.1 (733.9 to 815.5) | 1,031.5 (1,006.5 to 1,090.9) | 131.5 (130.5 to 139.8) | 7.2 (6.5 to 11.3) | 8.9 (8.4 to 9.2) | 144.7 (129.0 to 170.2) |
| 64 | 584.6 (569.4 to 594.5) | 858.7 (838.2 to 869.7) | 132.1 (126.9 to 138.9) | 8.5 (6.4 to 13.2) | 11.0 (10.9 to 11.3) | 154.0 (137.0 to 170.6) |
| 128 | 474.7 (455.7 to 512.9) | 754.0 (730.5 to 834.6) | 132.4 (129.9 to 187.6) | 9.0 (6.0 to 12.6) | 12.8 (12.4 to 13.4) | 153.9 (145.4 to 162.3) |

Median total time fell from 1,266 to 754 ms while median receipt time stayed near 132 ms. This supports testing a larger write size in Scribe's Rust sender on the same network. It does not establish the same savings in Scribe. The local 32 KiB change targets work after upload.

Effective throughput divides ZIP bytes by total time minus receipt time. Local and USB tests run sequentially in one process. Memory figures include retained runtime state and cannot be attributed solely to a particular buffer size.

### Final 32 KiB receiver on the Tab A7

The [final Wi-Fi run](player-p9-selected-wifi.json) used the same 8,390,810-byte ZIP and SHA-256 as the first run. All 20 local imports and 20 uploads passed after separate warmups. The isolated debug build also passed all three PDF instrumentation cases.

| Wi-Fi sender KiB | Write ms | Total ms | Receipt ms | Room ms | Effective MiB/s | PSS MiB |
| --- | --- | --- | --- | --- | --- | --- |
| 8 | 796.8 (784.8 to 812.8) | 1,022.4 (998.2 to 1,047.7) | 74.8 (69.4 to 75.6) | 8.5 (6.6 to 13.6) | 8.5 (8.2 to 8.6) | 138.9 (128.3 to 150.1) |
| 32 | 734.4 (712.2 to 800.2) | 961.5 (920.1 to 1,033.1) | 81.1 (71.7 to 87.5) | 10.3 (7.7 to 23.0) | 9.1 (8.5 to 9.4) | 145.3 (119.9 to 158.5) |
| 64 | 568.9 (549.7 to 602.3) | 785.5 (757.6 to 823.5) | 74.6 (69.2 to 77.0) | 11.0 (5.9 to 12.0) | 11.3 (10.7 to 11.6) | 133.6 (127.8 to 158.8) |
| 128 | 453.9 (445.5 to 482.0) | 653.8 (651.3 to 687.3) | 71.8 (68.2 to 74.8) | 8.7 (6.7 to 11.2) | 13.7 (13.0 to 13.9) | 142.0 (136.2 to 150.4) |

Median receipt times ranged from 71.8 to 81.1 ms across sender sizes, compared with 131.5 to 134.4 ms in the earlier session. Network and device conditions could differ between sessions. The paired local trials above provide the evidence for the buffer change. After cleanup, the only matching package was the original `app.auloud.player`.

## P15 payload baseline

[Raw byte counts and localhost timings](player-p9-codecs.json) use 60 seconds of seeded mono pink noise at 24 kHz. FFmpeg encodes and decodes each stream and ffprobe checks its metadata and MP3 packet size range. An uncompressed ZIP contains the audio alone or adds 512 KiB of seeded source bytes. The ZIP is a transport fixture without a bundle manifest. No source omission or new codec is enabled in Player. Two runs reproduced the byte counts.

| Codec and nominal rate | Audio bytes | ZIP alone | ZIP with source |
| --- | ---: | ---: | ---: |
| MP3 64 kbps | 480,620 | 480,748 | 1,005,142 |
| AAC 64 kbps | 487,748 | 487,876 | 1,012,270 |
| AAC 32 kbps | 247,852 | 247,980 | 772,374 |
| Opus 32 kbps | 207,033 | 207,163 | 731,557 |
| Opus 24 kbps | 152,824 | 152,954 | 677,348 |

Five alternating rounds POST each payload to a checksum-verifying localhost server. Host scheduling and hashing affect these small transfers. The wire savings depend on input and duration. These samples cannot establish narration quality, Android seeking, or decode power.

## Verification

Both isolated Full releases passed all three file-picker cases on the emulator. Both Core debug builds passed all three PDF instrumentation tests. Core release storage and launch probes completed once per variant as smoke checks. The original and reduced DEX match within each flavor in the [release inventory](player-p9-apks.json). The ordinary dual-ABI releases contain zero of the five tables and measure 6,740,890 bytes for Core and 61,131,822 bytes for Full.

Before selecting the bundle buffer, the combined gate `scripts/verify.ps1 player -Serial emulator-5574` passed 28 Python tests, voice search and EPUB import through the Android file picker. After selecting 32 KiB, the host gate ran again. Core and Full ran 1,937 and 1,977 JVM tests including three native skips each. A second run with the host DLL passed all six skipped tests. Lint reported no errors and 64 warnings per flavor. Both release builds, four license checks and two manifest checks passed. Ruff checked formatting and lint on the eight new P8 and P9 Python files.

## Reproduce

Build from `player/` with `$out` set to an existing artifact directory. Copy each output before changing flags. Use a dedicated device with the trial package names free. Only the trial builds should be installed on a personal device.

```powershell
.\gradlew.bat -PauloudPackageTrial=probe :app:assembleCoreDebugAndroidTest
Copy-Item app/build/outputs/apk/androidTest/core/debug/app-core-debug-androidTest.apk "$out/probe.apk"
foreach ($variant in 'base','tables','compressed','arm64','arm32') {
    $tasks = @(':app:assembleFullRelease')
    if ($variant -in 'base','tables') {
        $tasks += ':app:assembleCoreRelease', ':app:assembleCoreDebug', ':app:assembleCoreDebugAndroidTest'
    }
    .\gradlew.bat "-PauloudPackageTrial=$variant" @tasks
    if ($LASTEXITCODE) { throw $variant }
    Copy-Item app/build/outputs/apk/full/release/app-full-release.apk "$out/$variant-full.apk"
    if ($variant -in 'base','tables') {
        Copy-Item app/build/outputs/apk/core/release/app-core-release.apk "$out/$variant-core.apk"
        Copy-Item app/build/outputs/apk/core/debug/app-core-debug.apk "$out/$variant-debug.apk"
        Copy-Item app/build/outputs/apk/androidTest/core/debug/app-core-debug-androidTest.apk "$out/$variant-test.apk"
    }
}
```

For the PDF and transfer checks, set `$variant` to `base` or `tables` and install the matching Core debug and test pair. Use `--tunnel` only for the emulator or when separately labeling a USB control. The real LAN path requires a reachable private IPv4 address on the tablet's Wi-Fi interface. The test generates a one-session pairing code and closes the receiver on exit.

```powershell
$pkg = 'app.auloud.player.packbench'
adb -s $serial install -r -t "$out/$variant-debug.apk"
adb -s $serial install -r -t "$out/$variant-test.apk"
adb -s $serial shell am instrument -w -e class app.auloud.player.PdfPackageTest "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
python tools/transfer_trial.py --serial $serial
python tools/codec_baseline.py
```

For release measurements, replace the test APK with `probe.apk`. Finish the isolated app's welcome flow once. When the identical APK is already installed, verify its SHA-256 before reusing it. Otherwise install each release with `adb -s $serial install -r -t $apk`, wait three seconds, then run `python tools/package_trial.py $apk --serial $serial`. Use `--keep-awake` to send Shift after sampling while the isolated app has focus. Use `--profile` on the profile trial only. Run five rounds and reverse the order on even rounds. The forward sequence is Core baseline, reduced Core, Full baseline, Full baseline with profile, reduced Full, compressed Full, ARM64 Full, ARM32 Full. Keep the same empty library across runs and verify the display stays awake. Without a serial the command reads the APK on the host. After collecting results uninstall only `$pkg.test` and `$pkg`.

Run `scripts/verify.ps1 player -Serial emulator-5574` from the repository root against a dedicated emulator. The [P8 instructions](player-p8.md#verification) include the JNI rerun. Run Ruff lint and format checks with `--config scribe/pyproject.toml` for the new Python tools and tests.
