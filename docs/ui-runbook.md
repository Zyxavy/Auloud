# Scribe desktop runbook

The current desktop app is Tauri Scribe. For the shipped v3.0.0 portable
release, use the [archived egui runbook](archive/v3/ui-runbook.md).

## Start Scribe from source on Windows 11

Use the repository's Rust toolchain, an LTS version of Node that satisfies
`scribe-rs/scribe-app/package.json`, Python 3.11 or later with `uv`,
the WebView2 Runtime, and the Windows C++ build tools. Put `ffmpeg` and
`ffprobe` on `PATH` and install espeak-ng for Kokoro.

Run from the repo root in PowerShell:

```powershell
Push-Location scribe
uv sync --extra ui
Pop-Location
Set-Location scribe-rs/scribe-app
npm.cmd ci
npm.cmd run tauri dev
```

Scribe should report a running helper. Discovery tries the explicit
**Helper path** in Settings, the helper beside the executable, and the
repo's `scribe/.venv`, in that order. The default workspace is
`%USERPROFILE%\Auloud`. The [installer plan](plans/V4-Installer.md)
tracks packaging the helper and the notices for a clean Windows machine.

## First render and transfer

1. If either Kokoro file is missing, first-run setup opens. Download both
   files or select local copies. The Models screen checks the pinned size
   and SHA-256 before installing either. The pair needs about 337 MiB. When
   both files show **Verified**, choose **Play test sample** and listen for
   the spoken clip.
2. Choose a render device, then finish setup. You can return through
   **Settings > First-run wizard**. Settings applies the default device
   to render plans. Reopen a running Scribe to apply changes to its
   workspace or helper path.
3. In **Books**, choose **Add book** and pick an EPUB or PDF. Wait for the
   draft in **Jobs**, then select the book. Review the cast and any
   low-confidence quotes. **Voices** lets you play sample clips.
4. In **Make audio**, choose chapters or a PDF page range. Use **Check plan**,
   then **Make audio**. Watch the Jobs tray. After it finishes, use
   **Check audio** to verify the audiobook and see any file-level findings.
5. For Wi-Fi, put the PC and tablet on the same network. Open **Receive**
   in Player and use the displayed address and pairing code in Scribe's
   **Send to tablet** section. Open the book from the tablet library.
   To check a resend, save a mark and stop at a known position. Change a
   cast voice and re-render the same selection. Send it again and confirm
   that both apps show **Updated**, Player resumes near the saved position,
   and the mark still opens on the same passage. Repeating that send should
   show **Already on tablet**.
   For USB, copy to an absolute folder or removable drive and import the
   verified bundle in Player.
6. **Settings > Licenses** shows the notice, component list, and source
   offer from the `licenses/` folder beside the executable. The same
   screen is reachable when the helper is unavailable.

## Troubleshooting

| Symptom | What to check |
|---|---|
| No helper connected | Confirm that the source venv exists or that **Helper path** points to the intended helper. Save the setting and choose **Retry**. |
| Helper crashed or failed startup | Check `helper.log` in the workspace, fix the reported issue, and choose **Retry**. |
| Helper API mismatch | Use the desktop app and helper from the same checkout or release. |
| Model download fails verification | Retry or sideload copies that match the pinned release. A failed verification preserves the installed copy. |
| Voice sample is queued | Wait for the sample job in the tray and press **Play** again. |
| Can't reach the tablet | Leave Player's Receive screen open and confirm the address, current code, and shared network. |
| License files are missing from a source build | The screen identifies the missing files and the generator, `scribe/dev/gen_licenses.py`. |

## Owner checks

On Windows, check Narrator with a real book list, the quit prompt during
a live render, audible playback of a generated sample, and layout at
125% and 150% scaling. The dev laptop build and browser tests do not
substitute for these. TS10's Wi-Fi send and playback were confirmed by
the owner on the Galaxy Tab A7. Clean Windows installation is an
installer acceptance check.

## Desktop UI evidence

In `scribe-rs/scribe-app`, run `npm.cmd ci` and `.\node_modules\.bin\playwright.cmd install chromium` on first setup.
Free port 1420 so Playwright can launch this checkout's Vite server.
From the repo root, run `.\scripts\verify.ps1 desktop`.
Open `scribe-rs/scribe-app/playwright-report/index.html` for per-test screenshots
and failure traces. The keyboard render test attaches the checked plan and queued
job separately. The next run replaces the report. Windows CI saves it as
`desktop-playwright` for seven days.

Chromium drives the Svelte UI against fixture responses. The native WebView,
live helper, and actual audio output still need separate checks.

Scribe follows the Windows light or dark preference. Browser regression
runs use light by default. To check dark from PowerShell, set
`$env:AULOUD_TEST_THEME = 'dark'` before `npx.cmd playwright test --workers=4`
in `scribe-rs/scribe-app`. Screenshots are written to `tests/screenshots/`.

## Automated Player smoke tests

With owner approval, use a disposable, unlocked English emulator with an
offline English TTS voice. Confirm its serial with `adb devices`.
Run `.\scripts\verify.ps1 player -Quick -Serial emulator-5554` from the repo
root with the actual serial. This installs Core debug, changes voice settings
and imports a generated EPUB. The driver attempts to restore settings and
remove the test book. Use a disposable profile in case cleanup fails.

Each run writes `result.txt` and paired PNG and XML files under
`player/build/smoke/<timestamp>/`. Check the narrator match, empty search,
two-chapter summary, and imported Library entry. Keep these files local.
Without `-Serial`, verification skips the emulator, including in Windows CI.

Run `python player/tools/player_smoke.py --serial <serial>` from the repo root
after installing a debug APK on a dedicated test emulator. The suite covers
voice search and EPUB import through the Library and Android file picker.
Pass `voice-search` or `book-import` to run one journey. Reports are in
`player/build/smoke/`. Failed runs capture the UI hierarchy as XML when
available. Add `--screenshot-on-failure` for visual debugging. See the
[Player verification skill](../.cursor/skills/verify-player/SKILL.md) for
setup, device requirements, and how to add a journey.

## Player UI runbook (tablet)

1. Build with `gradlew.bat :app:assembleCoreDebug` in `player/`. With
   owner approval, install with
   `adb install -r player/app/build/outputs/apk/core/debug/app-core-debug.apk`.
2. With owner approval, launch using
   `adb shell am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n app.auloud.player/app.auloud.player.MainActivity`.
   The launcher intent preserves the expected Back behavior.
3. Switch Light and Dark in Player's **Settings > Reading**. Use the
   reader's **Text options** for sepia.
4. In portrait, check the Library, Now playing bar, book screen with
   Read along on and off, the sepia reader, Make audiobook sheet, chapter
   list, Settings, Voices, Receive, and import summary.
5. Use `adb exec-out screencap -p` for captures. Keep screenshots in the
   scratchpad unless the owner asks to store them in the repo.
6. With owner approval, set the device font scale to 1.3 and repeat the
   checks, then restore the previous scale. TalkBack, scroll smoothness,
   and screen-off playback need a person on the tablet.
7. Choose **Add book > Import EPUB or PDF** and pick a PDF with selectable
   text. Open the book and use **Listen now** with an offline Android voice.
   Try Previous sentence and Next sentence, pause, and resume. Use
   **Make audiobook** to render a chapter, then play the saved audio.
   Import a scanned-only PDF and check that Player explains why there is
   no text to read aloud.
8. In **Text options**, switch between **Scroll** and **Pages** in the
   middle of a long paragraph. Turn pages in both directions, change the
   text size, rotate, then reopen the book. During read-along, turn a page
   yourself and use **Back to now** to resume following the audio.
9. Open **Saved marks** in the reader. Bookmark a sentence, highlight a
   sentence, and select a longer highlight by tapping its start and end.
   Reopen the book, open a mark from another chapter, then remove a mark.
   Repeat in Scroll and Pages and check that saved highlights are visually
   distinct from spoken text.
10. Run the [Original PDF checks](#original-pdf-pdf3) for a local book and a picked storage folder. Keep the original PDF open during playback. Verify that the highlight follows each word when the voice supplies timing and each sentence otherwise.
11. With Wi-Fi off, open **Original EPUB** on an illustrated book with
    publisher fonts and styles. Navigate between sections and switch back
    to **Text view** while audio plays. Try a range bundle and a fixed-layout
    EPUB to check chapter matching and layout fidelity.
12. In the text reader, use a live Android voice that reports text ranges.
    Check word highlighting in an EPUB and a text PDF at two speeds. Skip
    a sentence and pause while a word is highlighted. On API 24, with an
    engine that supplies no ranges, or with recorded audio, check sentence
    highlighting instead.
13. Return to **Books & documents** after reading or listening. Open **Library options > Recent** and use **Continue** to reopen
    the most recent book at its saved chapter. Repeat after restarting the
    app, including a partially rendered book and a separate book with a
    different reader mode.
14. Open **Find in book** from a book's toolbar or reader menu. Search for
    words in another chapter and open a result while listening. Confirm that
    playback continues. Reopen the result and choose **Play from here**.
    Check the selected sentence in both a recorded chapter and a live chapter.

## Live speech with the screen locked (needs device test)

Use a self-made book with numbered sentences and at least three unrendered chapters. Record build, model, Android version, offline engine, voice, rate, battery settings, charge and timestamps. Set `$serial` to the approved tablet serial. These commands only read diagnostics. Use the installed application ID for an isolated build.

```powershell
$package = "app.auloud.player"
adb -s $serial shell dumpsys activity exit-info $package
adb -s $serial logcat -b main -b system -b crash -d -v threadtime
adb -s $serial shell dumpsys meminfo $package
adb -s $serial shell dumpsys media_session
adb -s $serial shell dumpsys power
```

Exit history requires Android 11 or later. On older devices use logcat. Capture before playback, at transitions and immediately after a stop, before relaunch. Match timestamps and PID to distinguish Java exceptions, native crashes, ANRs, low-memory kills and a live but stalled session. Compare session state and the two Auloud wake locks. Redact unrelated logs and book text before sharing. Missing exit history alone cannot identify the cause.

Run System TTS and Full neural voices separately. Sample total PSS, Java and native heap before and after long sentences and across chapter changes. Check for retained growth and peak memory on the low-RAM tablet. Profile separately from the unplugged endurance run.

On battery, lock the screen for two continuous hours across at least two automatic chapter changes. Require uninterrupted numbered speech in order, no process restart, skip or repeat, and matching highlight on unlock. Record final charge and memory. Separately test slow long sentences, pause beyond the watchdog deadline, resume, focus loss, unavailable next chapter and retry. Check that pause, failure and final stop leave neither lock held after cleanup and that playback resumes at the expected sentence. Repeat PDF6 across two 20-page boundaries.

The following checks need a device test. Record the voice, book, chapter or page, last audible sentence, notification state and both wake locks for each run.

- Pause or take audio focus immediately after Play, before the first callback. Check that neither lock remains held. Refuse focus on a PDF advance and check that Play resumes on the new page without moving the saved audible position early.
- Stall System speech before its first callback. In a preview, **Preparing speech** must clear and Play must retry without a false highlight. In a library book, Play must retry at the saved sentence.
- Switch from a recorded book to a stream-only book. Fail the next chapter and try notification Play. The earlier audio must stay absent. Reopen and check the saved sentence. Repeat using a manual jump, Previous and a partially recorded book.
- Cross a chapter while the stream has paused a running render. Fail the next handoff and check that only that render resumes. Repeat with a user pause and a guard pause. Neither may be overridden.
- On Full, check memory and engine starts after a neural failure. An allocation or native linkage failure must wait for manual retry, including after a successful sentence.

## Books and documents

Check the shelf at phone width and on a tablet. It should switch from one to two columns at 600 dp. Change the app theme through **Open menu > Settings**. Check the shelf, details, PDF controls and saved marks in both themes. Search by title or author. Use **Library options** for **Recent** and **Favorites**.

Tap a cover to see details. Check the cover above the title in portrait and beside it on a wide landscape tablet. **READ** opens the reader. The speaker opens listening. Back should return to details, then the shelf.

## Original PDF (PDF3)

Use a self-made, numbered 1,000-page PDF with mixed sizes, outline links, a landscape page 899 and a giant portrait page 900. Include selectable text and a blank page. Try preview and the imported book separately.

1. Record time to the first legible page. Tap the page count, enter **900**, tap **Go** and verify the printed number. Try **Back to page**, the scrubber and **Contents and marks > Contents**. During a fling, jump rapidly through 899, 903, 8, 901 and 900. Check that no stale image appears as page 900. Step back and forward to compare orientation.
2. Scroll across the boundary, then choose **Reading settings > Scroll mode > Horizontal**. Pinch over a detail, pan to both edges and swipe past an edge. Repeat **Zoom in** and **Zoom out** twice, then try 5× and **Fit width**. Cycle **Crop margins** through 20% and back to zero. Switch between **Night** and **Day** under **Color mode** and check pictures as well as text.
3. Leave a nonzero crop and zoom, pan, change the app theme, rotate and reopen. Compare page, relative position, mode and colors within each session. Tap the page to hide controls, browse, then tap again to restore them. Try the accessibility scroll and pan actions.
4. In an unrendered book, try **Read from here** across a chapter boundary and on a blank page. Check the first spoken sentence and the no-text message. During live speech and again with a timed Scribe PDF, browse away without moving playback. Tap **Back to now** and check the current spoken page.
5. On a low-memory device, repeat 100 forward and backward jumps three times. Record peak and settled PSS, handles, frame times and cache allocations separately. Compare cache bytes with one eighth of maximum heap clamped to 12–24 MiB. Check the 1,200-pixel bitmap long edge and look for accumulating memory or stale frames.

For the isolated benchmark, use the [P7 build and install commands](perf/player-p7.md) on the current checkout with `-PauloudReaderBenchmark` and an approved device. Use only the `app.auloud.player.readerbench` APK pair. Set `$serial` to the device serial and run the interaction suite.

```powershell
adb -s $serial shell am instrument -w -e class app.auloud.player.reader.ReaderInteractionTest app.auloud.player.readerbench.test/androidx.test.runner.AndroidJUnitRunner
```

The mixed-size case requests the rapid sequence above, repeats button zoom twice and checks pages 899 and 900, bitmap fidelity and height. The rapid navigation byte total measures rendered output. It cannot establish cache occupancy or first legible paint.

## Original PDF selection (PDF4)

Use the isolated reader APK pair and ReaderInteractionTest above. Long-press the third repeated line on page 7 of the reader fixture, choose **Select sentence** and close the selection. Check that the page stays at 7. Also drag each handle across lines, copy into a local scratch field and compare the exact passage. Repeat after crop, zoom and rotation. In continuous mode, select a word on the lower visible sheet. Confirm that browsing and selection leave the audio position alone.

With the isolated performance APK pair, run the production extractor on the self-made PDF1 pages. The test checks the pixel ink under selected characters, hit offsets, rotated and cropped sheets, column uncertainty, dehyphenation, repeated text and the image-only page.

```powershell
adb -s $serial shell am instrument -w -e class app.auloud.player.ingest.PdfSelectionDeviceTest app.auloud.player.performance.test/androidx.test.runner.AndroidJUnitRunner
```

Check the restricted-copy and missing-source states separately. Neither should expose copied text. On an imported unrendered PDF, select the second of two repeated sentences. Check that the selection menu appears beside the text without moving the page. Tap **Start TTS here** and listen for the sentence after the second occurrence. A mismatch should leave playback alone.

## PDF preview speech (PDF5)

Use the isolated Core reader benchmark APKs from PDF3. Choose a working offline English System TTS voice and expect short spoken test sentences. The preview test uses the last of 24 self-made pages and the service test uses numbered sentences with a blank page.

```powershell
adb -s $serial shell am instrument -w -e class app.auloud.player.reader.ReaderInteractionTest,app.auloud.player.reader.PdfSpeechDeviceTest app.auloud.player.readerbench.test/androidx.test.runner.AndroidJUnitRunner
```

The preview test long-presses the third repeated line before any import and checks the first reported sentence. The service test starts on the second sentence of page 20, checks page 21, skips image-only page 22 and ends on 23. These tests observe service callbacks. Capture audio separately to measure onset and confirm what was heard.

For original PDF, `browseCanReturnToSpeechOrRestartOnVisiblePage` checks that **Back to now** returns to page 24 and **Stream from here** starts on the browsed page 23. The short-hold fixture uses 380 ms on a tablet with the standard 500 ms Android hold setting. With a library PDF, scroll until the top sheet shows only its bottom margin and the next sheet shows text. Check that streaming starts on that next sheet. Zoom twice and wait for the visible tiles to refine. Verify the spoken word remains inside the highlighted sentence after panning, then send the app to Home and check speech progress on return.

On API 26 and later, `originalEpubHighlightsAcrossSectionsAndClearsWhenStopped` checks actual WebView pixels for three simulated sentence IDs across two local sections, then clears the highlight. For a live check, open a retained EPUB and choose **Original EPUB** during playback. Check that the sentence follows speech, manual section changes stay put and **Go to current chapter** restores following. In PDF preview and EPUB, try pause, resume, both sentence buttons and speed. Compare first start and warm resume separately using the same offline voice and rate.

For the manual journey, start a fresh 1,000-page import and jump to page 900. Select a late sentence and choose **Start TTS here**. Check that browsing leaves speech alone, **Back to now** returns to the highlighted sentence and closing a selection preserves the current voice position. Repeat after adjusting zoom, speed and voice. Stop during preparation and open a second book. Check for stale sound or highlights. Try a revoked source and an unavailable voice. Record failures separately from silent scans.

For a mixed-layout check, import a self-made PDF with numbered chapter headings, code, footnotes, repeated prose and a chart. Select a word above the chart. **Speak selection** must stop at the end of the selected range. **Start TTS here** must start the containing sentence and continue. Check that a subsequent spoken sentence on a mixed page is highlighted. Pause, open **Chapters**, choose a different chapter and press Play. Check both restart choices. During active playback, browse away, then choose **Stream from here**. The viewport must stay on the requested sheet during preparation. Repeat with a late chapter from an older import. An ambiguous duplicate must never start a different occurrence.

## Background PDF speech (PDF6)

The PDF5 reader instrumentation also stops and resumes a reader while changing pages. It checks that the stopped reader reports no new frame and shows the requested sheet on return. A second case stops the activity on page 20, waits for page 21 from the speech service, resumes and recreates the activity, and checks the remaining callback sequence. The media controller test pauses, seeks to a different sentence and confirms that only a speech callback advances listening progress. The preview test clears the in-memory resume store after playback ends, recreates the activity and checks that **Resume listening** reads the saved sentence. These activity tests leave the display on.

For the separate physical trial, record the model, API, voice, battery level, charging status and power settings. Use a self-made PDF with short numbered sentences and enough pages for two hours. Lock during preparation, during a sentence and during a page change in separate trials. Verify notification, headset and lock-screen controls, focus interruptions, headset disconnect and sleep timer. Unlock after at least one page transition and compare the displayed passage to the voice. Stop, reopen the same source and check the last audible sentence independently of the viewport. Repeat with revoked access and a changed source.

For endurance, unplug the tablet, record start time and charge, and leave it locked for two hours with at least two 20-page boundaries. Record the expected and observed sequence, memory samples, end charge and interruptions. Keep plugged-in runs separate from battery evidence.

## PDF library actions (PDF7)

Use a self-made text PDF with numbered sentences. Listen from a late sentence, browse to another page without moving audio and let preparation finish. Reopen the book through **Read** and check the browsed page. Use **Listen** and compare the first audible sentence with the saved passage. Repeat after process restart. A mismatch must never guess between repeated passages.

Pick the same bytes twice and check for one device entry. Change the bytes at the same location and check for a separate entry. Verify that a Scribe edition and a chapter range keep their own positions. Mark one edition as a favorite, restart and check the favorites and recent lists in both narrow and wide layouts.

Open **Generate audiobook**. Dismissing the options must leave audio and saved positions alone. Generate one chapter, interrupt a later chapter and retry. Check both recorded and live chapters, Original and Text, and an EPUB and a bundle without retained source. Record the device, build, provider, voice and any gaps in playback.

## Original-page marks and search (PDF8)

Use a private copy of a numbered fixture. Bookmark a late page. Long-press the third occurrence of a repeated phrase and choose **Highlight or note**. Save two marks with different colors, edit a note and check **Contents and marks > Quotes** after rotation and restart. Zoom and crop, evict the page by jumping far away and return. Speak the marked sentence and check that the saved underline remains visible. Delete one mark, complete import and check that only the surviving marks transfer to the device edition. Verify that the source bytes are unchanged.

Open **Search PDF** off the first page. Cancel while results are partial, resume and check a late match. Open the result, return to the previous page, then try explicit playback. Check that browsing alone leaves audio unchanged. Include a blank page, a restricted PDF, a changed source, large text, TalkBack, both color modes and a narrow window.

## Unlocked PDF measurements (PDF9)

Use the isolated reader APK pair and the approved device serial. The following case creates its own 1,000-page fixture. It runs three passes of 100 forward and 100 reverse jumps. Retain the three PDF9 lines. Each records the 200 elapsed times to the page draw callback in milliseconds, the largest observed cache size, PSS sampled every tenth jump, PSS after two seconds idle and the process file descriptor count. A value of -1 means the descriptor count was unavailable. Draw timings include polling at 5 ms intervals.

```powershell
adb -s $serial shell am instrument -w -e class app.auloud.player.reader.PdfJumpDeviceTest app.auloud.player.readerbench.test/androidx.test.runner.AndroidJUnitRunner
```

For the [PDF1 comparison](perf/player-pdf1.md#reproduce-the-baseline), build from `player/` with the following command. Verify package IDs before installing only the isolated performance pair. The release trial uses the debug signing key and keeps app entry points for instrumentation. Its shrinker output differs from the distribution APK. Report bitmap readiness separately from paint and TTS callbacks separately from captured audio.

```powershell
.\gradlew.bat -PauloudPerformanceBenchmark -PauloudPdfReleaseTrial :app:assembleCoreRelease :app:assembleCoreReleaseAndroidTest
```

Save the jump log as UTF-8 and run `python tools/pdf9_summary.py build/pdf1-repeat/measurements.jsonl build/jumps.log` from `player/`. The summary separates forward and reverse draw times and groups speech by page target and driver state. It reports the nearest-rank p95. Keep raw logs local because the PDF1 driver includes device identifiers.

## Picked PDF preview (PDF2)

On an approved API 24 or 31 device, follow the [PDF1 setup](perf/player-pdf1.md) to install the isolated benchmark APK pair. Use only `app.auloud.player.performance` for these checks. With `$serial` set to that device, run the blocked-import test separately from the picker checks.

```powershell
adb -s $serial shell am instrument -w -r -e class app.auloud.player.ingest.PdfPreviewDeviceTest app.auloud.player.performance.test/androidx.test.runner.AndroidJUnitRunner
```

1. Put a fresh, numbered 1,000-page PDF from PDF1 in Downloads. In the benchmark app, choose **Add book > Import EPUB or PDF**. Pick the local file. Check that page 1 is legible before import finishes.
2. Tap the page count, enter **900** and tap **Go**. Verify the printed number. Try **Previous page** and **Next page** to return to 900. Record picker return, first legible page, jump time and peak memory alongside PDF1.
3. During chapter preparation, force-stop the benchmark app in Android Settings. Relaunch and check that no partial book appears. Tap **Resume PDF** and verify page 900. Repeat during a slow direct copy after a page appears. Expect a fresh copy and the last displayed page if the source is unchanged and accessible.
4. After copying finishes, cancel preparation and tap **Close**. Overwrite the test PDF at the same URI with a visibly different PDF. Tap **Resume PDF** and check for page 1 of the replacement. Repeat with the same length and first 8 KiB. The cached page may appear briefly before page 1 replaces it. Check that only the new content reaches import. Remove the source after copying and verify that **Resume PDF** still opens the replacement offline. A fresh picker selection always starts on page 1 and cannot test replacement detection.
5. Pick a PDF through a stream-only provider. Check KB progress, tap **Cancel** mid-copy, then **Retry**. Check that copying restarts and the page appears after copying. Cancel during import and check that the page remains readable. Try **Reselect** with a protected or damaged PDF, then recover with a readable file. Check that cancelled imports leave no partial Library entry.

## Favorite Player voices

Open **Settings > Choose voices**, then open either voice menu. Tap the star beside a voice to save it. The selected voice also has a star beside its preview button, so you can save it right after previewing it. Starred voices appear first in Settings, book voice settings, and the comparison picker. Tap the filled star to remove a favorite. Check that favorites survive reopening Player and that tapping a star leaves the current voice selected.

Open a voice picker and type a name, locale, or voice code in **Search voices**. Pick a match, then reopen the picker and check that the search starts empty. In **Compare voice**, check that searching for the primary voice does not return it. In the experimental dialogue pickers, test both searching and **Use Dialogue**.

## Experimental live dialogue voices

Open **Settings > Voices > Three live voices (experimental)**. With it off, Player uses Narrator + Dialogue. Turn it on and pick two installed Android voices, then start a live chapter. Try `“Wait,” she said.` and `“Go,” he replied.` along with a quote with no speech tag. Check that the first two quotes use their assigned voices and the untagged quote uses Dialogue. Select **Use Dialogue** to clear either choice. Change the switch during a live chapter and load a new chapter to check the change.

For a debug APK, start `python player/tools/live_voice_probe.py --serial <serial> --seconds 60` before tapping **Listen**. Repeat the same passage at the same rate with the experiment off and on. Alternate the order across runs. Compare tap-to-first-start and gaps between TTS callbacks for unchanged and changed voice IDs. The probe skips planned pauses. These callbacks cannot measure the exact audible gap. The PSS samples cover the Player process only. Listen for wrong voices and use the reported sentence IDs to locate them.

## Recorded word highlighting

Use the [alignment model and vocabulary](perf/recorded-word-alignment-2026-12-09.md#reproduce) on the PC. Run this command in `scribe/` with the exact JSON and recording installed on the tablet. Keep the output files outside the book.

```powershell
uv run python -m dev.recorded_word_alignment <model-dir> <chapter-json> <audio> --output report.json --player-file words.json
```

Copy `words.json` to Downloads. In the recorded chapter, turn on **Read along** and open **Text options**. Choose **Import word timings**. Player keeps a private cache, which Android can clear. Import again after a new recording or a text edit. The file limit is 4 MiB per chapter.

Check the first and last words, a backward seek, a rate change, and a chapter change in Scroll and Pages. Check that a mismatched file leaves working timings intact. A sentence without verified words keeps the sentence highlight.

## Tablet discovery and delivery

For a controlled Windows loopback check, build the native CLI and point the
Player JVM tests at it. The receiver imports a synthetic book, then checks
that sending it again reports a duplicate. No tablet is involved.

```powershell
cargo build --manifest-path scribe-rs/Cargo.toml --locked -p scribe-cli
$env:AULOUD_TEST_SCRIBE_RS = (Resolve-Path scribe-rs/target/debug/scribe-rs.exe).Path
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\verify.ps1 player
```

Repeat these owner checks on Galaxy Tab E and Galaxy Tab A7 on trusted Wi-Fi.

1. Keep Receive closed. Find tablet should return no entry for that tablet.
   Open Receive and compare the discovered address and port with the screen.
2. Select a result after entering a code and checking the address. Both must
   clear. Check the address, enter the displayed code and send a short book.
   Confirm it plays and a second send reports a duplicate.
3. Stop, leave and background Receive separately. Repeat discovery after each
   and check that the old code fails after reopening. Try manual IP entry
   with discovery unavailable and verify folder transfer still works.
4. Send from the CLI using private stdin. Check the receipt in Scribe and
   playback on the tablet. Verify a wrong code leaves the receipt unchanged.
5. Enable Open Send when ready and build a range alongside an older export.
   Verify the range is selected with no upload. Repeat with a speech finding
   and a failed audio check. Both must block the handoff.

## Review local speaker suggestions

Run Scribe draft first. In Ollama, install a local model and disable cloud features. Restart the server so `/api/status` reports that cloud features are disabled. [Ollama local settings](https://docs.ollama.com/faq#how-do-i-disable-ollamas-cloud-features)

```powershell
uv run scribe suggest-speakers '<draft-work-directory>' --model '<installed-name:tag>' --limit 20
```

Each result includes the quote, its chapter, block and quote numbers, the rule's speaker, and the model's suggested speaker or null. Only low-confidence quotes without matching manual overrides are sent to the loopback server. Review a suggestion before adding the proposed quote-key override in Cast. The next build reuses the sentence cache for unaffected lines.
