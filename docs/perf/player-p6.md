# P6 speech reuse

[Issue 71](https://github.com/Zyxavy/Auloud/issues/71) covers backward replay, reopening a book and rendering speech that Player already synthesized. Full Player shares the cache between verified Piper Lessac Medium and Kitten Nano FP32 playback and rendering. The two models have separate keys. Android's live speech API does not expose equivalent PCM. Core, other local packs, previews and device speed checks continue to bypass the cache.

## What gets reused

A cache entry holds one exact synthesis request. A split starting sentence only matches another request for the same fragment. A full sentence, changed punctuation, a different voice or a speed change requires new audio. Player scopes entries to the book and hashes the engine namespace, library version, verified model and supporting files, pronunciation tree, voice ID, speed bits, text and processing version. The database stores no sentence text. Model and pronunciation checks run when binding a live engine or first using a render engine. Their I/O is outside the warm replay measurement.

The cache stores mono float32 samples and their native rate before gain, pauses or resampling. A hit returns those samples to the existing playback or render pipeline. Render timing still comes from actual sample counts. SQLite publishes the header and all 256 KiB chunks in one transaction. The reader checks the rate, count, chunk order, lengths and CRC before handing audio to the caller. Storage failures fall back to synthesis.

The shared budget is 64 MiB. Each entry counts four bytes per sample, 128 bytes for metadata, twice the UTF-8 byte length of its book and cache keys, and 32 bytes per chunk. This estimates row and index space. SQLite pages, journal files and free pages can increase physical disk usage. The oldest access across books is evicted first. Player batches recency updates until the next insertion, 256 distinct hits or a clean close. A process kill can lose the last batch of access times. Requests above 2,097,152 samples bypass storage to bound allocations on reads. Pronunciation trees above 512 entries, eight directory levels or 32 MiB bypass reuse. Android may evict the private cache. Deleting a book removes its rows and revokes earlier sessions so delayed synthesis cannot restore them.

## Measurement plan

Keep reuse if each backward replay returns the exact primed samples with no new inference, all five paired replay times beat direct synthesis and the ranges separate. Compare storage separately. Keep the existing recovery spool unless packed storage improves the cost of sequential rendering. Consider additional Rust work only if conversion or peak scanning accounts for substantial time relative to the synthesis it serves.

The test warms the real Piper engine twice. Each side processes the same eight sentences before revisiting the first. The timer measures the request to complete PCM, excluding model verification, priming, playback queues and the speaker. The cached side also closes SQLite, opens a new render wrapper and checks exact sample equality and the synthesis counter again. The direct side checks for non-silent generated audio. The trial order reverses on each pair.

The storage test uses the same eight outputs in five alternating pairs. Loose files use the render spool's PCM16 representation. SQLite preserves float32 for reuse before processing. File lengths exclude filesystem allocation rounding. Process counters from `/proc/self/io` include unrelated process activity and sampling overhead. They cannot count physical flash operations. Reads can be served from the OS page cache.

## Galaxy Tab A7 results

The SM-T500 ran Android 12 (API 31) on external power with the isolated Full debug build. The [raw trials, counters and artifact hashes](player-p6-device.json) include the initial and final runs. The final run used the same Piper Lessac Medium model as P3. Each cell gives the median and range of five alternating pairs.

| Backward replay | Direct synthesis | Cache hit |
| --- | ---: | ---: |
| Request to complete PCM, ms | 544.07 (503.25 to 582.58) | 2.49 (2.45 to 2.66) |
| Inference calls per replay | 1 (1 to 1) | 0 (0 to 0) |

All five hits matched the primed samples exactly. The render wrapper reused them after reopening SQLite in all five trials. Direct synthesis can produce different lengths on separate runs. The test checked the cached result against its own source audio. Skipping inference explains the latency difference. No claim about audible seek latency or Kitten performance follows from this test.

| Eight sentences | Loose PCM16 | SQLite float32 |
| --- | ---: | ---: |
| Files | 8 | 4 |
| File bytes | 502,272 | 1,085,520 |
| Write calls during population | 8 | 922 |
| Process bytes written during population | 548,864 | 2,650,112 (2,629,632 to 2,711,552) |
| Read calls during replay, including open and close | 18 | 279 |
| Write calls during replay, including open and close | 0 | 26 |
| Process bytes written during replay, including open and close | 0 | 167,936 (159,744 to 167,936) |

Values without a range were identical in all five trials. Both sides reported zero storage bytes read, consistent with warm filesystem caches. The original SQLite implementation wrote recency on each hit. Its read phase made 54 write calls in each trial. Batching reduced that count to 26 in the final run. The two runs used independently synthesized audio and had slightly different byte counts. SQLite still costs more for sequential writes. Retain the loose recovery spool and reserve SQLite for exact replay and reuse.

Kotlin PCM16 conversion and peak scanning took 61.82 ms (60.39 to 349.33) for the eight sentences. Decoding took 1.59 ms (1.58 to 36.69). The first trial was slowest. The cache hit path needs neither conversion. [Phase 3](rust-migration-phase3.md) already provides optional native assembly. This run gives no reason to add another JNI path for replay.

## Export and recovery

The storage suite passed all eight tests covering multi-chunk audio, main-thread avoidance, book deletion, eviction, reopening, concurrent access, broken or incomplete data and a database page limit. Corruption and interrupted rows were injected directly. No physical power loss was induced. The separate replay and export tests both passed. Both isolated packages were removed. Production Player remained installed.

The export test started with four cached 500 ms tones and an empty render spool. Rendering made zero additional synthesis calls. The Android decoder sought to the last sentence. Scribe validated the retrieved bundle. FFprobe reported mono AAC-LC at 24 kHz. FFmpeg silence detection placed the three later tone starts at 1.000042, 2.000042 and 3.000042 seconds. The timed chapter is 4,000 ms and the decoded audio ends at 4.010667 seconds.

## Reproduce

Base commit `da317fe`. Run these commands from the repository root.

```powershell
.\scripts\verify.ps1 player
Push-Location player
$dll = (Resolve-Path build/host-audio).Path
.\gradlew.bat "-PauloudHostAudio=$dll" :app:testCoreDebugUnitTest --tests '*NativeSentenceTest' :app:testFullDebugUnitTest --tests '*NativeSentenceTest'
.\gradlew.bat -PauloudSpeechBenchmark :app:assembleFullDebug :app:assembleFullDebugAndroidTest
Pop-Location
git diff --check
```

On an approved tablet, verify the two isolated package names are unused before installing. Use the [P3 staging instructions](player-p3.md#reproduce) for the verified `piper` directory alone. Set the package to `app.auloud.player.speechbench` and the device serial explicitly.

```powershell
$pkg = 'app.auloud.player.speechbench'
$runner = "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb -s $serial install -t player/app/build/outputs/apk/full/debug/app-full-debug.apk
adb -s $serial install -t player/app/build/outputs/apk/androidTest/full/debug/app-full-debug-androidTest.apk
adb -s $serial shell run-as $pkg mkdir -p files
# Stage files/voices/piper here.
adb -s $serial shell am instrument -w -e class app.auloud.player.tts.SqliteSpeechCacheTest $runner
adb -s $serial shell am instrument -w -e class app.auloud.player.render.SpeechExportTest $runner
adb -s $serial shell am instrument -w -e class app.auloud.player.tts.SpeechReplayTest $runner
```

Retrieve `files/p6-export/manifest.json`, `text/ch001.json` and `audio/ch001.m4a` under that export directory with binary-safe `adb exec-out run-as`. From `scribe/` run `uv run scribe validate <export-directory>`. Probe the audio with `ffprobe -v error -show_streams -show_format -of json <m4a>`. Remove only the two isolated packages after saving the results.

## Verification record

The initial compile ran before the SQLite implementation arrived. Two playback tests then exposed missing IDs in their mock manifests. The focused rerun passed after adding IDs. The first full lint run read the source during an edit and flagged indentation at a stale line number. Both lint tasks passed on the final source with zero errors and 65 warnings each. No lint rules were suppressed.

The final Player script passed all 19 automation tests. Core passed 1,928 JVM cases and Full passed 1,968. Both skipped three native cases by default. All six passed with the host JNI library. Both release builds used the debug signing fallback. Four license scans, both manifest checks and `git diff --check` passed. The general UI smoke suite requires a dedicated emulator and was skipped.
