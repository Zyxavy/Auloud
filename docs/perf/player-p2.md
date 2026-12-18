# P2. Publish the first chapter before preparing the rest

[Issue 67](https://github.com/Zyxavy/Auloud/issues/67) targets time to first reading. Player now splits sentences and tags dialogue as it writes each chapter. The library publishes chapter one with the complete manifest. Later chapters leave the pending queue one by one. The reader can retry a jump once the requested text arrives.

Structure discovery still reads the source before publication. EPUB needs final merges and titles, and PDF omits empty page ranges. The importer keeps the remaining cleaned blocks and the manifest in memory. Only the current chapter needs split sentences, dialogue tags and serialized JSON. This bounds preparation work in memory by the size of one chapter. Total memory can still grow with book size.

## Results

Chapter one became available earlier in all five pairs for both EPUB sizes and the 100-page PDF. The 100-chapter EPUB saved 248 ms between medians, or 27.4%. The 100-page PDF saved 133 ms, or 5.0%. The 20-page PDF fits in one chapter, so there is no later preparation to defer. Its median rose by 11 ms. The ranges for complete import time overlap for every fixture. Sampled peak memory showed no consistent reduction.

The table shows median [minimum, maximum]. First measures library publication after chapter one is in place. Reopen measures a warm read of the library entry, manifest and first chapter. Neither includes drawing the screen. Peak PSS samples the Player process at roughly 100 ms intervals and can miss brief spikes. [Raw measurements](player-p2.jsonl) include starting PSS and sample counts.

| Format | Chapters or pages | Build | First, ms | Complete, ms | Reopen, ms | Peak PSS, KiB |
| --- | ---: | --- | ---: | ---: | ---: | ---: |
| EPUB | 20 | base | 348 [320, 353] | 473 [440, 524] | 10 [8, 13] | 30,148 [30,022, 30,199] |
| EPUB | 20 | candidate | 276 [267, 283] | 472 [465, 487] | 9 [8, 11] | 30,223 [30,076, 30,261] |
| EPUB | 100 | base | 906 [893, 912] | 1,230 [1,207, 1,297] | 9 [8, 10] | 70,829 [68,783, 70,998] |
| EPUB | 100 | candidate | 658 [656, 686] | 1,258 [1,243, 1,341] | 9 [9, 10] | 70,697 [70,335, 71,009] |
| PDF | 20 | base | 985 [978, 987] | 1,023 [1,016, 1,077] | 39 [30, 54] | 91,302 [91,177, 94,185] |
| PDF | 20 | candidate | 996 [986, 1,010] | 1,042 [1,030, 1,091] | 41 [36, 51] | 91,440 [91,224, 91,839] |
| PDF | 100 | base | 2,659 [2,590, 2,687] | 2,772 [2,693, 2,841] | 13 [13, 15] | 83,997 [82,782, 89,509] |
| PDF | 100 | candidate | 2,526 [2,493, 2,537] | 2,783 [2,744, 2,859] | 14 [12, 20] | 84,300 [77,865, 86,920] |

## Reproduce

On 2026-12-18 the Galaxy Tab A7 SM-T500 ran Android 12, API 31, build T500XXS8CXG1. It was on AC at 100% battery. Battery temperature went from 30.0 to 30.5 C and thermal status stayed at 0 at both readings. Base uses the saved [P1](player-baseline.md) APK from `0416e3d`. Candidate uses `fb9dee2` on top of `4c7f89b`. The same instrumentation APK ran on both sides.

- Base SHA-256 `4AB1B9CBB1FE8276A78FD818244314B38F261374BB76DE6946343E7D2813576E`
- Candidate SHA-256 `CBDD2526E4E7D48B5F005520EB93C4318048246CC070CA17716DA459132BE3D0`
- Test SHA-256 `B4EFD70D594C184EE0E9E67C7E80F7ECE7B38CD9A53F3049807DB5E3BF7D10B1`

Use the P1 build, package checks and cleanup instructions. Install the test APK once. Alternate base then candidate for odd pairs and candidate then base for even pairs. For each side use `adb -s $serial install -r $apk` for the isolated app. Run this command once per size, 20 then 100, for five pairs.

```powershell
adb -s $serial shell am instrument -w -e class app.auloud.player.ingest.ImportBaselineTest -e trials 1 -e count $size app.auloud.player.performance.test/androidx.test.runner.AndroidJUnitRunner
```

Each invocation imports EPUB then PDF in a fresh instrumentation process. The original P1 report grouped five trials in one process. Compare only the paired numbers here. All 20 invocations passed, each with two expected measurements. Both isolated packages were removed and the installed Player remained.

## Correctness and checks

A temporary JVM comparison compiled the P1 importer alongside P2 and held the clock fixed. Reports and every output file matched byte for byte, including chapter IDs, roles and manifests. Inputs were the Scribe golden EPUB, two generated EPUBs with normal and tiny chapters, and a 61-page fake PDF text source. The tablet runs used actual PDF files.

Regression tests verify publication before later preparation, cancellation during PDF preparation, retrying a jump and recovering from an interrupted EPUB. The recovery test takes a snapshot at publication, runs the startup sweep and imports again. Recovery restarts the import. The device test did not kill an Android process. The initial reader test checked the state before the asynchronous read finished. It now waits for the reader's state changes.

`./scripts/verify.ps1 player` passed all nine driver tests, 1,879 core and 1,908 full JVM tests, both lint checks, both release builds, license scans and manifest checks. Three native tests per flavor skipped by default. All six passed separately with `-PauloudHostAudio` pointing to `player/build/host-audio` and `--tests '*NativeSentenceTest'` on both debug unit test tasks. Local releases used the debug signing fallback. Kotlin formatting was reviewed against nearby files and `git diff --check 4c7f89b` passed. The general UI smoke run requires a dedicated emulator and was skipped. No Tab E measurements were taken.