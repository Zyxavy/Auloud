# Player Design (Android)

Target: Samsung Galaxy Tab E, Android 7.1.1 (`minSdk 24`). Kotlin, Jetpack Compose, Media3. Core flavor: Apache-2.0; full flavor: GPL-3.0 (D-126 option A, see `08-Licenses.md` section 5).

## 1. Principles

- A player first: v1 only read bundles (`03-BundleSpec.md`). Since v2 it also ingests EPUBs (Slice 9) and renders its own audio on-device (Slices 8/10); Scribe on the PC stays the multi-voice path.
- Low memory: stream audio, load one chapter's JSON at a time.
- Playback lives in a service; the UI is a client of it.
- One source of truth for position: the player's `positionMs` plus the chapter index.

## 2. Structure

Single activity, Compose UI, MVVM, manual dependency wiring (add Hilt later only if needed).

```
app/
  data/
    bundle/     BundleModels.kt, BundleParser.kt, BundleValidator.kt
    storage/    BundleStorage.kt (interface), FileBundleStorage.kt
    db/         AppDatabase, BookEntity, ProgressEntity, SettingsEntity, Daos
    repo/       LibraryRepository, ProgressRepository, SettingsRepository
  playback/
    PlaybackService.kt   (MediaSessionService)
    PlaybackController.kt (client wrapper for the UI)
    SleepTimer.kt
  tts/          (v2 Slice 8, PW5)
    TtsEngine.kt         (interface + TtsVoice/SynthesizedAudio/TtsRole)
    TtsCapabilities.kt   (multi-speaker, load cost, sample rate)
    EngineRegistry.kt    (namespace routing, hand-built, no DI)
    TtsVoiceStore.kt     (narrator/dialogue voice + speed interface)
    PrefsTtsStore.kt     (SharedPreferences impl, own keys)
  ui/
    library/    LibraryScreen, LibraryViewModel
    reader/     ReaderScreen, ReaderViewModel, ReaderState, SentenceIndex
    chapters/   ChapterListScreen
    settings/   SettingsScreen
    theme/
  util/
```

## 3. Data

**Bundle models** (kotlinx.serialization): `Manifest`, `ChapterInfo`, `ChapterText`, `Block`, `Sentence`, `Span`, `PageMark`. Unknown JSON keys are ignored.

**Room**

- `BookEntity(id, title, author, type, bundlePath, coverPath, durationMs, addedAt)`
- `ProgressEntity(bookId, chapterIndex, positionMs, mode, updatedAt)`
- `SettingsEntity` (or DataStore): speed, font size, theme, sleep timer default, last mode.

**Storage abstraction** `BundleStorage { list(); open(path): InputStream; uriFor(path): Uri }`. v1 watches user-chosen folders (system folder picker, SAF persistable grants) with an auto-created shared-internal `/Auloud` default (needs `WRITE_EXTERNAL_STORAGE`); microSD arrives as a persisted tree URI. Keeping it behind an interface means later Android versions can evolve storage without touching the rest.

## 3b. Import

1. User picks watch folders (or the app uses the auto-created shared-internal `/Auloud`).
2. `BundleParser` reads `manifest.json`, `BundleValidator` runs light checks (files exist, chapters listed, durations plausible, chapter JSON well-formed).
3. Insert or update the book in Room by manifest `id`. A bad chapter is flagged and skipped in playback, with a transient message; missing chapter text stays a reader-only message while audio continues.

## 4. Playback service

- `PlaybackService : MediaSessionService` with an `ExoPlayer`.
- Playlist = one `MediaItem` per chapter (file URI, metadata: title, book, cover).
- `setWakeMode(C.WAKE_MODE_LOCAL)`, audio focus handling on, `setHandleAudioBecomingNoisy(true)` (pause when headphones unplug).
- Foreground notification via Media3's default provider (play/pause, previous/next chapter, seek).
- Speed via `PlaybackParameters` (0.75x to 2.0x, pitch preserved).
- Progress saved: every 5 seconds while playing, plus on pause, on chapter change, and on service destroy.
- Auto-advance to the next chapter; stop at the end of the book and mark it finished.
- `SleepTimer`: counts down (or "end of chapter") and pauses playback with a short fade.
- UI talks to the service through a `MediaController` wrapped by `PlaybackController`, exposing `StateFlow<PlaybackState>`.

**Screen-off playback.** The foreground media service owns the notification and MediaSession. ExoPlayer manages recorded audio. Live speech uses two separate, non-reference-counted partial wake locks.

- `StreamPlayer` acquires `Auloud:stream` after audio focus is granted. Pause, completion, failure and release give it up. `StreamSession` holds `Auloud:streamgap` during automatic advance and PDF preparation. It ends the gap when Play returns, including refused focus, or on cancellation, failure or end of book. A pause or focus loss before the first speech callback can therefore release both locks promptly. The platform limits each gap acquisition to 60 seconds. Its held state determines whether to acquire again.
- Chapter and PDF builders return a prepared driver or a refusal. The session runs both on IO with a 60-second timeout. Blocking providers can delay cancellation. The builder owns the driver until return, then the session owns it until the voice factory succeeds. Main checks the load and speech generations before attaching a player or publishing a notice. Stale results close without publishing. Cancellation propagates.
- A manual jump silences the outgoing voice immediately. Automatic advance keeps it reporting buffering. Both retain the MediaSession attachment until a replacement or paused fallback takes over. The voice owns shutdown through load, attachment and Play failures. If even the fallback swap fails, the session retains the silent player until it can detach safely.
- `RenderedPlaylist` clears the previous book before a live book takes ownership. The paused fallback installs only the current book's recorded chapters, or stays empty for a stream-only book. A paused fallback cannot replace a sentence save with a rendered position. Rendered saves require the matching loaded book, player and media. Same-book stream replacements retain a render pause until exit or rollback. Only the render loop that accepted the pause can resume, and a user or guard pause takes precedence (D-134).
- `StreamCore` tracks up to four sentences ahead plus silence and a possible split first sentence. Attempt IDs reject stale callbacks. Later speech retires earlier entries, including silence with missing callbacks. System TTS uses a service pool with at most one idle engine and a separate callback prefix per lease. Replacement retires the old lease before building. Service shutdown closes the pool.
- The System speech watchdog follows the oldest queued request. It restarts the deadline on first start or a change of head. Allow 30 seconds plus the scaled silence duration or 400 ms per character divided by the clamped speech rate. The watchdog only reports expiry. `StreamPlayer` pauses once, retains the resume sentence and releases its lock. The book saves that sentence and offers Play to retry. Only an actual sentence start resets the failure count during playback. Pausing or replacing the queue cancels the timer.
- Neural synthesis and playback workers have separate stall checks. The playback head drives progress. Shutdown releases the engine off Main. The four-second or 256 KiB PCM limit excludes the synthesized float sentence. A transient book failure permits one automatic reload before speech. Allocation and native linkage failures retain their category through ordered callbacks and require manual retry, even after a successful sentence. Other JVM errors propagate. Native process death still needs device diagnostics.

## 5. Reader view

**State**: `ReaderState(chapterIndex, chapter, mode, followAudio, currentSid, positionMs, isPlaying)`.

**Modes**

- Read only: no audio needed; scroll position saved as the nearest `sid`, mapped to `start_ms`.
- Listen only: reader UI can be hidden or minimal (title, cover, controls).
- Read + listen: highlight follows audio.

**Sentence index**: on chapter load, build an array of `(start_ms, sid)` sorted by time. Finding the current sentence is a binary search on `positionMs`. A ticker reads the player position about every 200 ms while playing.

**Rendering**

- `LazyColumn` with one item per block.
- A paragraph is one `Text` with an `AnnotatedString`; italic/bold `spans` applied; the current sentence gets a background highlight span. Only the block containing the current sentence recomposes when it changes.
- Auto-scroll: keep the current block roughly in the upper third of the screen.
- **Follow state machine:** `Following` (default in read + listen) becomes `Detached` on manual scroll; a "back to now" button returns to `Following` and scrolls to the current sentence.
- Tap a sentence: seek to its `start_ms`, set `Following`. Use `pointerInput` with text layout offset hit testing to find the tapped sentence.
- Font size, line spacing and theme (light, dark, sepia) from settings, also reachable from a text-options sheet in the reader (size, spacing, sepia, speaker names).
- Sepia is a reader-only palette; the highlight is a rounded background that reads in light, dark and sepia.
- Tap a sentence: a small "Play from here?" bar at the bottom (Jump or Cancel; Back dismisses it) replaces the old dialog. It stacks above "Back to now".
- Speaker cues: in multi-voice books, each dialogue block shows the speaker name (uppercase) beside it on wide screens and above it under 600 dp. Narrator and plain dialogue get no cue, and the setting can turn cues off.

### Original EPUB and live playback

In a retained EPUB, choose **Original EPUB** to keep the publisher's layout. The WebView serves the sanitized current section and local assets from the archive. JavaScript and network loads stay disabled. A unique opening identifies the chapter, then sentence IDs map to text nodes in reading order. An ambiguous opening leaves the book readable without a guessed highlight. Use **Text view** for the extracted chapter.

The active sentence follows playback across sections. **Previous section** and **Next section** allow browsing independently. **Go to current chapter** restores following. The shared live controls below the document offer previous sentence, play or pause, next sentence and speed. The step buttons operate within the active page or chapter.

PlaybackService keeps at most one idle Android speech engine. Each new owner prefixes its utterance IDs so late events from a prior page cannot advance the new page. Service teardown releases the idle engine. PDF preview can silently warm the offline narrator with a fixed word while idle. The preview text stays out of warm-up requests.

### Original PDF (PDF3)

The reader paints a bounded page preview first and refines stretched areas with screen-resolution tiles. Each tile uses the same crop, zoom and page position as the selection and speech overlays. Previews and tiles share the bitmap budget. The reader prepares selectable text for up to two visible pages after scrolling settles and closes the private extraction document on exit.

Hold a word to select it. The default trigger is 300 ms and longer accessibility delays remain available. During speech the active word has a stronger tint than the sentence around it. Voices without word timing highlight the sentence. After scrolling away, **Back to now** returns to the current speech position. **Stream from here** switches playback to the sentence containing the first visible text. A scan or ambiguous reading order may have no usable position.

Preview and **Original PDF** share controls. Scroll the rows sideways for more options. Tap the page to hide or restore them, or choose **Hide controls**. **Text view** offers highlights, marks and adjustable type. Books without a retained PDF open in Text view.

- Scroll vertically across pages by default. Choose **Horizontal pages** to swipe between pages. When zoomed, drag past the horizontal edge to turn. **Continuous scroll** switches back. Use **Previous page** and **Next page** for single steps. Accessibility actions scroll up or down and pan left or right.
- Pinch and pan, or use **Zoom in** and **Zoom out** in 0.5 steps from 1× to 5×. **Fit width** resets zoom and centers horizontally. **Crop margins** cycles from 0% to 20% per edge in 5% steps. **Night colors** inverts the whole page, including pictures. **Day colors** restores it.
- Enter a **Page** within the displayed count and tap **Go**, release the scrubber or choose an **Outline** entry. **Back to page** returns once to the previous drawn view and keeps the current colors. Outline lookup makes a temporary copy up to 100 MiB and visits up to 4,096 distinct entries. It skips unresolved destinations and distinguishes an empty list from an open failure.

Player saves the last drawn page, relative offsets, zoom, crop, mode, colors and audio follow after 250 ms of inactivity and on closing. Each preview session has its own settings and resumes at its requested page. Library books use the manifest ID and source hash. A following book opens at the known audio page. Controls reopen visible and jump history expires.

Browsing by gesture, page turn or jump suspends follow without seeking. **Back to now** returns to the timed page or live sentence’s page. In an unrendered book, **Read from here** becomes available after the requested page draws. It finds the first sentence on that page, checking the current chapter first and loading other chapters one at a time. A successful start restores follow if still on that page. Pages without readable text stay visible. Preview starts speech from a selection.

Android PdfRenderer renders serially, starting with the requested page, then the next page and any further visible pages. A native render may finish after a jump. Player discards obsolete results and reports a frame only after drawing the current matching bitmap. This callback gates preview import. First legible paint needs separate observation.

The bitmap cache uses one eighth of maximum heap, clamped to 12–24 MiB. Each bitmap’s long edge is at most 1,200 pixels. Player can skip lower-priority pages to retain the current one. The last good frame, work in progress and Android display references can consume memory outside the cache.

### Original PDF selection (PDF4)

Long-press a visible word to request text for that sheet. Selection uses the same integer crop and destination rectangles as the bitmap. Drag either endpoint or choose **Select sentence**. Selection is transient and suspends follow. The document stays visible if extraction fails, copying is restricted or the page has no text.

**Start TTS here** starts continuous playback at the containing sentence. **Speak selection** reads only the chosen range through the playback service and stops without replacing the saved preview position. For imported speech, first align the complete page, then look for unique matching text around the tap. A chart, footnote or code block elsewhere on the page does not veto a verified passage. If repeated text cannot be distinguished, the reader keeps the selection and offers excerpt speech.

On an unrendered device import, **Chapters** looks for numbered English chapter headings at page openings. It reads one chapter file at a time and retains only destinations. Page groups remain the storage and playback units and serve as navigation when no headings are found. Selecting a detected heading browses to that sheet without seeking audio. After browsing, Play offers the new position or the previous listening position. Pause remains immediate.

### PDF preview speech (PDF5)

Choose **Start TTS here** on a selection in the preview. Player starts at the containing sentence and keeps the source visible while preparing speech. The service receives a one-use token and uses the selected text already in memory. It can read the next sheet from the private copy once staging completes. Loading a page does not move the highlight.

The active sentence is drawn only when the selected or imported text matches the visible sheet. The selection cache prepares up to two visible or neighboring sheets. A press takes priority over speculative extraction. Speech uses a separate two-sheet geometry cache. A manual scroll or selection suspends follow. **Back to now** returns to the voice without seeking. Missing geometry falls back to page-level follow. When only part of the sentence matches, highlight only verified text and never project a word outside it.

The [isolated reader tests](ui-runbook.md#pdf-preview-speech-pdf5) check a start before import and speech across an empty page. The active request is process-local. It does not publish a partial book or write page-local sentence IDs to library progress.

### Background PDF speech (PDF6)

The service prepares speech independently of the reader. A stopped reader closes its bitmap renderer. The playback service holds a bounded wake lock during preparation and hands off to the speech player when playback starts. An interrupted start or a preparation timeout releases the lock. Initial focus refusal ends the preview with an error. A refused advance stays paused at the new page and retains the previous audible position. If System speech times out before the first callback, **Preparing speech** gives way to Play for manual retry. No text is highlighted or saved as spoken until a sentence starts.

**Resume listening** checks the preview session, page count, text of the saved page, sentence number and exact character range. Player stores the coordinates and hashes of the page and sentence in a single preference record. Starting speech in a different preview replaces this record. A paused seek or a prefetched page leaves the record unchanged. The record is written asynchronously, so abrupt process loss can leave an earlier sentence saved.

Reopening alone never starts audio. A mismatch clears the stale position. Access errors leave it available for retry. See the [device checks](ui-runbook.md#background-pdf-speech-pdf6).

### PDF library and preview handoff (PDF7)

The library filters the same book list by saved progress time or favorite ID. A book without saved progress does not appear in Recent. Favorites stay local and survive a missing folder. Deleting the book clears its favorite. The overflow menu opens Read, Listen or the generation options for an unfinished book. Opening the options does not start rendering. A recorded chapter uses the player. Listen on an unrecorded chapter requests live speech at the saved chapter and sentence.

After import and again on dismissal, compare the preview with the retained source and validated device manifest. A source hash alone cannot identify a book. Scribe and range editions keep their own IDs. Transfer the viewport separately from audio. Only a verified page and passage may supply a bundle sentence ID or recorded start time. A Room transaction rejects the update if another save arrived during alignment. Preview speech remains owned by PlaybackService.

The session retains the last drawn viewport in memory so closing during a pending preferences write still transfers the displayed zoom and position. If preview speech advances after dismissal, the import ViewModel attempts a final alignment when speech stops. This work runs independently of the next pick and requires the original session, its source and the ViewModel to remain available.

### Original PDF marks and search (PDF8)

Bookmarks point to a page. Highlights store the page, offsets, text digests, a short quote, a color and an optional note in app-private preferences. They do not modify the PDF. A page or quote mismatch leaves the mark in the list without drawing a guessed rectangle. Visible pages share the same drawing transform as selection and speech. Saved marks have a colored underline that remains visible under the moving speech overlay. The editor limits new marks to 500 per book. A verified preview merge preserves existing notes even if the total exceeds that limit.

Search starts on the current page and reports partial results as pages arrive. Cancel pauses the scan. Resume continues it. Search keeps bounded in-memory indexes for two sources and uses a temporary private PDF copy during extraction. Results are capped at 100 with up to 25 per page. Opening a result selects the match and detaches the viewport from speech. Use the return action to restore the previous page or explicitly play a verified match.

### Picked PDF preview (PDF2)

**Add book > Import EPUB or PDF** starts a private preview. For a seekable source, Player displays the first or saved page before copying the PDF. For a stream, Player shows copy progress in KB and opens the completed private copy. Import waits for a displayed page. Use **Previous page**, **Next page** or **Page** and **Go**. If a later page fails, the last good page stays visible with **Retry page** and **Stay here**.

**Cancel** stops preparation. After cancellation or failure, **Retry** repeats preparation, **Reselect** opens the picker and **Close** returns to Library. Retry can copy first if direct opening failed. Player requests lasting read access where available and never resumes a partial copy.

When import is idle, Library offers **Resume PDF** for one session. A fresh pick starts on page 1 and replaces the recent session once a page appears. Until then, a pending pick is available only if there is no previous session. Player saves the last displayed page separately from listening progress.

With a complete copy, Player checks the reported size and up to the first 8 KiB. An obvious replacement starts on page 1. Otherwise Player renders the saved page from the copy, then compares the remaining bytes before import. A late difference can briefly show the previous page. Player discards that preview, opens a new session on page 1 and imports only the replacement. If the provider reports the source missing, Player reopens the complete copy and keeps its source stamp.

After interruption before the copy finishes, Player checks available size and modification metadata and a hash of up to the first 8 KiB for a seekable source. A replacement with the same metadata and prefix can inherit the saved page.

Preview speech is available through **Start TTS here** (PDF5). Only complete imports appear as Library books. Scans without extractable text can still display pages.

## 6. Screens

The look follows `DESIGN.md` (On Air, D-229): Source Serif 4 for titles and reading, light, dark and sepia reader colors, first launch follows the system theme.

**First run.** Three pages, shown once: Welcome ("Get started"), Books (use Auloud's folder or add a folder), and Battery (one sentence on why, then "Open battery settings" or "Not now"; skipped when the exemption is already granted). An update never shows Welcome again.

**Shell.** A navigation rail (wide) or bar (narrow) with Library, Now playing and Settings (the only way to Settings; no gear in the Library top bar). The rail collapses with a menu button ("Hide navigation") and a menu button at the start of each top bar ("Show navigation") brings it back; the choice is remembered, and a Now playing bar over the Library while a book plays. One back stack (Compose Navigation, D-231): Back from a book returns to the previous entry, Back on the Library leaves the app.

**Library.** A cover grid with title, author and a status chip per book ("On air" while it plays), an Add book button, an overflow menu on each cover and a plain empty state with the same Add book action. Receive from your computer opens from the Library menu and from Settings.

**Book.** Listen first: cover, chapter rail, time left, a big play button, 30 s skips, speed, sleep and Voices chips. The "Read along" switch shows the reader beside (wide) or under (narrow) the player and never stops audio. Unrendered and partial books land here too, with "Make audiobook" in a sheet that shows plain progress ("Making audio: chapter 3 of 40") with pause, resume and cancel.

**Reader.** Source Serif 4 at 18/29 sp on a 34 em measure, light, dark and sepia, a text-options sheet (size, spacing, sepia, speaker names, dialogue color), a rounded sentence highlight, speaker cues on multi-voice books, and a "Play from here?" bar (Jump, Cancel) when you tap away from the playing sentence.

**Chapters.** A list with titles, durations and the current chapter marked; tap to jump. Plain empty and error states.

**Voices.** Role cards for narrator and dialogue, friendly voice names from the voice locale, a preview button per voice and the engine name in secondary text.

**Import.** "Adding book" shows the chapter name, a phase line, a silence line when nothing moves, and Cancel. "Book added" shows title, chapters, words and Done first; "Removed while cleaning" and "Notes" are collapsed lists. Already in library, cancelled and failed each have their own plain screen.

**Settings.** Flat rounded groups (12 dp, thin dividers) in a column at most 720 dp wide; theme and font size are segmented choices. Sections: Playback (default speed, keep playing with the screen off), Reading (font, theme, dialogue marking), Voices (choose voices, voice app links), Library and storage (watch folders, receive books from your computer), About (licenses, version). A Developer section (reader preview, spike screen) exists only in debug builds.

**Receive.** Shows the address and code to type on the PC, with Stop, Start again and Retry states. The tablet reports **Received** for a new book, **Updated** for a changed copy with the same book ID, and **Already on tablet** when all incoming files match. An update keeps the library entry, saved progress, and marks under the existing book ID. If that book is loaded, playback stops so its next open prepares the new files.

Navigation: Compose Navigation, a single back stack (Library, Book, Settings, Receive).

## 7. Edge cases

- Incoming call or other app takes audio focus: pause, resume when focus returns (if it was playing).
- Bluetooth disconnect: pause.
- Missing or corrupt MP3/JSON: skip that chapter, show a snackbar, keep the rest playable.
- App swiped from recents: playback should continue (test on the Tab E; if Samsung kills it, document the setting the user must change).
- Storage removed (microSD ejected): pause and show a message; resume when it returns.
- Very long chapters: never load more than the current chapter's JSON.

## 8. Libraries

| Purpose | Library |
| --- | --- |
| UI | Jetpack Compose (Material 3), Navigation Compose |
| Playback | `androidx.media3` (exoplayer, session, ui minimal) |
| Storage/DB | Room, DataStore (settings) |
| JSON | kotlinx.serialization |
| Async | Kotlin coroutines and Flow |
| Images | Coil |
| Testing | JUnit, Turbine, Compose UI tests, MockK |

Check that the versions you pick still support `minSdk 24`.

## 9. Build and release

- Build variants: `debug` (with logging overlay: position, current `sid`, chapter), `release` (minified with keep rules, `versionName 2.1.0`, `versionCode 3`, `core` and `full` flavors per D-126/D-128, ARM-only native libs per D-129). Preview/debug entries are gated behind `BuildConfig.DEBUG` and absent in release.
- Sideload the APK first; publish to F-Droid or GitHub releases when open-sourcing (see licenses doc, later).
- Permissions: `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE` (shared-internal `/Auloud` default), `FOREGROUND_SERVICE` (declared, harmless on API 24), `WAKE_LOCK`, and `INTERNET` for the LAN-only Wi-Fi bundle receiver (Slice 20 TR1, D-167; no cloud, receiver only while its screen is open, no `ACCESS_WIFI_STATE`). v1 and early v2 shipped without `INTERNET`; the merged core/full release manifests and `aapt dump permissions` confirm the current set. `ACCESS_NETWORK_STATE` comes from an AndroidX dependency (accepted since v1).

## 10. On-device TTS (v2 Slice 8)

Pluggable engines behind `tts/TtsEngine.kt` (D-065): voice list, `TtsCapabilities` (multi-speaker, load cost MB, sample rate), `synthesize(text, voice, speed)` returning PCM. Voice ids are namespaced per engine (`kokoro:af_heart`, `piper:<model>`, `system:<voice>`); `EngineRegistry` routes on the prefix (first colon wins, so Android system names with colons survive). Two-voice roles only (`TtsRole.Narrator/Dialogue`, D-071); the engine is implied by the voice id, so there is no separate engine setting (`TtsVoiceStore`, `PrefsTtsStore` on the shared `auloud_settings` file, speeds clamped 0.5x-2x). No DI framework (P3): the registry is constructed where needed, fakes in JVM tests. PW6 adds the System TTS tier: `SystemTtsDriver` seam (all framework calls isolated; production `AndroidSystemTtsDriver` on async init + utterance-listener latch, network voices excluded) with `SystemTtsAdapter` mapping `system:<name>` ids, clamping speeds, rendering to temp WAVs and decoding to PCM (exact engine rate per call). PW8 adds voice settings + audition: `VoiceMapper` (keep-offered, same-local-id, else first-sorted role default; recommendation is a static table until Slice 7), `AudioPlayer` seam (`AudioTrackAudioPlayer`, static 16-bit writes, never the book session), `VoiceAuditionViewModel` (plain class, store is truth, preview/stop/clear) + `VoiceAuditionScreen` (engine row, role cards, speed steppers) pushed from a settings entry. Engine re-render waits for Slice 10. PW7a adds sideloaded model-pack discovery (`ModelPacks`: conventional `/Auloud/models/` + SD `Auloud/models/` scan, filename listing, no picker/store/deletion; files are the user's); engine binding waits for the Slice 7 gate. PW7b binds sherpa Piper (`SherpaPiperEngine`: complete-pack detection, lazy per-voice native instances, PCM direct, `PiperHandle` seam; JNI untested on JVM by construction) and wires it into the audition host when packs exist (released on dispose). PW7's SHIP decision is decided (D-126: option A - full ships GPL-3.0; SHIP path owned by VC1). No new dependency beyond the approved sherpa AAR, no permission, no manifest change in PW5-8.
