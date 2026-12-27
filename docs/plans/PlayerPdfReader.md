# Android Player PDF reader and screen-off speech

[GitHub tracker #83](https://github.com/Zyxavy/Auloud/issues/83) | [Roadmap](../04-Roadmap.md#android-player-pdf-reader-and-screen-off-speech-l) | [Player design](../06-PlayerDesign.md)

As of 2026-12-22, PDF1 and PDF2 have partial results on the Galaxy Tab A7. The first usable reading milestone is PDF3, the listening milestone is PDF6 and release acceptance is PDF9.

## The reading experience

A reader picks a 1,000-page textbook, jumps to page 900 and zooms into a diagram. They select the paragraph underneath and choose **Read from here**. The sentence lights up on the original page as the voice starts. They turn the screen off, listen through a chapter boundary and unlock to find the current sentence. They can look back at the diagram without interrupting speech, then tap **Back to now**.

Use Player's existing cover grid, reader controls, themes and Now playing bar. A tap on empty space toggles controls. A tap on text offers playback from that sentence. During playback, confirm jumps with the existing **Play from here?** action. Scrolling, selecting, searching and opening a note never seek by themselves. Keep the source page visible when text preparation fails.

## Current behavior and proposed changes

- [D-269](../DECISIONS.md#d-269-open-pdfs-in-their-original-layout-and-install-voice-packs-locally) covers retained pages and page-level speech. Today, PdfStructure extracts 20-page ranges and skips empty ones. Page numbers alone cannot locate a selected phrase or identify a chapter by division.
- [P10](../perf/player-p10.md) measured earlier first-chapter discovery, not first paint or audible speech. Keep D-265's complete publication rule and existing PDFBox path. Prove placement and latency before considering a different engine. Any dependency change needs separate approval and license review.
- [P7](../perf/player-p7.md) reduced bitmap allocations. Measure scroll frame times separately. Preserve the long-edge cap, cancel offscreen work and evict by bytes. Budget for 1.5 GB devices, keep one chapter JSON resident and guard newer APIs above minSdk 24.
- Keep English speech on device, System TTS in Core and installed offline voices in Full. Use the existing foreground media session. Keep network access limited to the LAN receiver. No changes to the [bundle contract](../03-BundleSpec.md), Scribe or the source PDF.

## State and recovery

| Event | Expected result |
| --- | --- |
| Pick or reopen | Open a seekable source through BundleStorage. Retain permission where possible. Use a private local copy if needed. A temporary session can reopen from recent documents while validation runs. |
| Show a page | Render first. Give a selected speech request priority over neighboring pages, search, thumbnails and generation. Start with the current page and one page ahead. Cancel stale work after jumps. |
| Select text | Store the page number, original character range, nearby quote and source identity. Derive line rectangles in page space. Keep a mapping through whitespace cleanup and dehyphenation. Cache geometry separately from durable marks. |
| Listen or browse | Track the last audible sentence separately from the viewport. Save at sentence transitions, pause and stop. Never advance saved listening progress to prefetched speech. Restore follow only if it was enabled. |
| Prepare a device book | Resolve the temporary session to the device source ID after hashing. Reuse matching device entries. Move anchors transactionally and keep unresolved ones accessible. Only validated chapters with a complete manifest enter bundle playback. |
| Generate audio | Use the existing render path once chapter preparation finishes. Keep chapter IDs stable and convert a verified sentence to its timed offset. Offer the nearest known page if exact alignment fails. |
| Lose the source | Pause, save progress and offer to locate it. Check identity before restoring marks. A different file at the same location starts a separate session. Discard incomplete cache writes after a crash. |
| Encounter a scan | Keep the page visible. Offer the next readable page when starting there. During continuous listening skip empty pages once and stop cleanly at the end. A read error must remain distinguishable from an empty page. |

## Work packages

Use one package per implementation change. PDF3 and PDF4 share a page transform and can proceed after PDF2. PDF6 and PDF7 share the audible position defined in PDF5. Keep each box open until its evidence is recorded.

### [~] [PDF1](https://github.com/Zyxavy/Auloud/issues/84) Measure PDF opening, speech startup and text placement

The [initial baseline](../perf/player-pdf1.md) records bitmap readiness, speech callbacks and placement on API 31. Placement assertions passed on all three fixtures, excluding damaged pages. Rotated text still split words. API 24, first legible page timing and audible onset remain open.

Build reproducible, self-made PDFs of 20, 100 and 1,000 pages with numbered sentences. Include a late target, mixed page sizes, rotation, crop offsets, columns, hyphenation, repeated lines, scans and a damaged later page. Reuse P7 and P10 fixtures where possible.

- [~] Trace picker return to first legible page, Listen to first audible speech, peak memory and pages touched. Separate cold opens, reopens and cold versus warm voices.
- [~] Prove that the existing renderer and PDFBox can map text to visible lines on API 24 and 31, or record failing cases and evaluate alternatives before adoption.
- [x] Publish baseline, fixture recipe and overlay examples. Reproduce today's full-import wait separately from reopening an imported book.

### [~] [PDF2](https://github.com/Zyxavy/Auloud/issues/85) Open the first or saved page before full import

Depends on PDF1.

The [tablet report](../perf/player-pdf2.md) records ten passing preview runs on the final build. An earlier build resumed page 900 after a cold restart. PdfPreviewTest covers blocked extraction, cancellation, lost access and low space with test doubles. First legible page timing and recovery with real providers remain open.

Give a selected PDF a private, resumable reading session through BundleStorage. Prioritize the requested page over hashing, thumbnails, indexing and chapter assembly. Keep progress visible and cancellable when a provider needs a local copy.

- [x] Open directly on page 1 or the saved page while a test double blocks later extraction. Jump to page 900 without processing pages 1 through 899.
- [~] Exercise cancellation, revoked access, low space, damaged and protected PDFs, and restart during preparation. Preserve the last good position and offer retry or reselect.
- [~] Show no incomplete bundle in the library. Record first-page times and memory against PDF1.

### [~] [PDF3](https://github.com/Zyxavy/Auloud/issues/86) Add continuous scrolling, page turns and zoom

Depends on PDF2.

Extend OriginalPdfView and PdfPageDocument. Offer vertical continuous scrolling and horizontal paging, pinch zoom, pan, fit width, adjustable margin crop and reversible night colors. Keep the artwork and controls consistent with Player. The [reader design](../06-PlayerDesign.md#original-pdf-pdf3) covers the shared preview and book controls.

`.\scripts\verify.ps1 player` exited 0. All 45 Python tests passed. Core passed 1,953 tests and skipped 3. Full passed 1,995 and skipped 3. Both variants passed all six `PdfViewportTest` cases. Lint, release builds, license checks and manifest checks passed. The isolated `-PauloudReaderBenchmark` build produced both Core debug and AndroidTest APKs.

Workflow D Android readiness (receipt `20261223T053446430Z-c151028e`) exited 2 with 0 passed, 0 failed and 4 skipped because no device was connected. Gesture, rotation, memory and all other [device acceptance checks](../ui-runbook.md#original-pdf-pdf3) remain open.

- [ ] Provide page count, scrubber, numeric jump, outline when present and a way back after a jump. Hide controls for reading and expose accessible alternatives to gestures.
- [ ] Restore page, viewport and preferences after rotation and reopening. Cancel obsolete renders on a fling and bound cached bytes by device budget.
- [ ] Exercise rapid jumps, mixed sizes, giant pages, theme changes and repeated zoom on low memory. Verify page 900 never shows a stale page bitmap.

### [~] [PDF4](https://github.com/Zyxavy/Auloud/issues/87) Select text and map sentences onto original pages

Depends on PDF2.

Extract the requested page and bounded neighbors on demand. Retain a reversible mapping from cleaned speech text to source character ranges and line rectangles in page coordinates. Share transforms with rendering for zoom, crop, scroll and rotation.

WP23 adds [selection in Original view](../06-PlayerDesign.md#original-pdf-selection-pdf4) and [device checks](../ui-runbook.md#original-pdf-selection-pdf4). The reader extracts only the pressed sheet. A new selection can reuse that sheet while it remains selected. Otherwise PDFBox needs a fresh temporary copy of the source. A selection above the 65,536 glyph limit fails without publishing a truncated passage. There is no persistent geometry cache or neighboring-page extraction yet.

`.\scripts\verify.ps1 player` exited 0. All 45 automation tests passed. Core passed 1,978 JVM tests and Full passed 2,020 with three skipped in each flavor. Both passed 64 PDF tests. Lint, both release builds, license scans and manifest checks passed. The emulator journey was skipped.

On 2026-12-27 the SM-T500 Android 12 reported 4/4 Chariot readiness checks (exit 0, receipt `20261227T030737602Z-6313cbc2`). The isolated Core debug performance suite passed PdfPreviewDeviceTest, PdfSelectionDeviceTest and PdfPlacementTest (3/3, placement count 1,000). The selection test used pages 1 to 7 of its own 20-page fixture. ReaderInteractionTest passed 4/4 including long-press, sentence expansion, mixed-size page 900 and rapid navigation. Two zoom checks initially timed out because Zoom out was clipped in the 360 dp window. The driver now scrolls the toolbar. Device checks still open include manual handle drags, copied contents, restricted files, recurring headers, audible starts and API 24.

- [ ] Long-press, adjust selection handles, copy permitted text or choose Read from here. Route speech to the exact sentence when PDF5 lands. Test duplicate phrases, ligatures, line wraps and rotated pages.
- [ ] Check reading order on columns and recurring headers. Flag uncertain order and offer Text view where available. Never draw a guessed match.
- [ ] Keep image-only pages readable with an explicit no-text state. Respect document permissions. Verify round-trip hit tests and overlay alignment with PDF1 fixtures.

### [~] [PDF5](https://github.com/Zyxavy/Auloud/issues/88) Stream from a selected sentence and follow speech on the PDF

Depends on PDF3, PDF4.

Feed the existing on-device speech path from the selected passage before full import. Prepare a bounded queue ahead of playback. Advance the overlay from actual playback events. Keep recorded playback on its existing timing path.

WP24 implements [preview speech](../06-PlayerDesign.md#pdf-preview-speech-pdf5). The [Core reader benchmark](../ui-runbook.md#pdf-preview-speech-pdf5) on SM-T500 Android 12 passed 6/6 on 2026-12-27. The preview selected the third occurrence on page 24 without a library entry. The service reported page 20 sentence 2, page 21 sentence 1 and page 23 sentence 1, skipping empty page 22, then stopped. The callback checks did not measure audible onset. The service limits a single advance to 51 consecutive blank sheets. Check long runs of scans, voice changes, recorded fallback and actual audio on device before closing.

`.\scripts\verify.ps1 player` exited 0. All 45 automation tests, lint, both release builds, license scans and manifest checks passed. The emulator journey was skipped. Both JVM suites passed 89 PDF tests per flavor. Core passed 2,006 tests and Full passed 2,048 with three skipped in each.

WP24 follow-up, 2026-12-27. The Full release on SM-T500 displayed 19 detected chapter headings in an existing 878-page import. Page 771 started at the chapter heading after the [footnote and document lifetime fixes](../DECISIONS.md#d-272-match-pdf-speech-locally-and-bound-document-opens). The same process continued across jumps to pages 137 and 72. After Home, service progress advanced from sentence 212 to 214 and the reader returned on page 73. The sample did not measure speaker onset. Some Google TTS jumps took several seconds to update the highlight. Repeat with other voices and longer sessions. Screen-off endurance and API 24 remain open.

- [ ] Start at a late sentence without scanning the book. Cross page 20 to 21 and blank pages without missing or repeating text. Invalidate pending output on seek, stop, voice change and book switch.
- [ ] Show a temporary sentence highlight, refining to words only with trustworthy ranges. Follow page turns, suspend follow during browsing and offer Back to now without changing audio.
- [ ] Verify warm startup, rapid taps, speed changes, missing voice fallback and end of document. Preserve page-only sync for legacy marks and Text view for omitted originals.

### [~] [PDF6](https://github.com/Zyxavy/Auloud/issues/89) Keep PDF speech running with the screen locked

Depends on PDF5.

PlaybackService owns the source, cursor and bounded speech queue independently of reader UI. Reuse StreamSession and the existing media controls. Prepare text with the screen off while suspending bitmap work for a hidden reader.

WP25 adds [explicit listening resume](../06-PlayerDesign.md#background-pdf-speech-pdf6). On 2026-12-27 the isolated Core reader suite passed 8/8 on the SM-T500, Android 12, USB power (Chariot readiness 4/4, exit 0, receipt `20261227T042307181Z-a875cc50`). The service crossed page 20 to 21 while the activity was stopped and finished after recreation. A stopped reader reported no new frames during a requested page change and displayed page 19 on return. Pausing and seeking through the media controller preserved the last spoken position until resume.

The first resume run crashed when a controller connected and Compose reused the wrong state slot. Keeping the playback collector in composition fixed the crash. The passing run cleared the in-memory store, recreated the activity, checked silent reopening and explicitly resumed at the saved page and sentence. This simulates loss of transient state. It does not kill the Android process. Physical screen lock, battery endurance, notifications, headset interruptions and API 24 remain open. The owner deferred lock trials.

Full Player verification passed on the corrected build. The driver ran 45 tests. Core passed 2,020 JVM tests and Full passed 2,062, with three skipped per flavor. Lint, both release builds, license scans and manifest checks passed. The isolated tablet run was separate from the emulator journeys.

- [ ] Lock during first synthesis, between utterances and at a page boundary. Verify notification, headset and lock-screen play, pause and skip plus sleep timer, focus loss and headset disconnect.
- [ ] Release wake locks and work on stop, failures and timeout. Simulate UI recreation, process loss, storage loss and denied service start. Restore the last audible sentence on explicit resume.
- [ ] Unlock to the spoken passage. Record a two-hour Tab A7 run across at least two 20-page boundaries with no unexplained stops, skips or repeats. Report battery and memory.

### [~] [PDF7](https://github.com/Zyxavy/Auloud/issues/90) Unify PDF reading, listening and generation in the library

Depends on PDF2, PDF5.

WP26 adds [library actions and preview handoff](../06-PlayerDesign.md#pdf-library-and-preview-handoff-pdf7). On 2026-12-27 the isolated Core reader suite passed 9/9 on the SM-T500 with Android 12. Chariot readiness passed 4/4, exit 0, receipt `20261227T045242068Z-8273d91c`. A self-made Harbor entry dispatched Read, Listen and Generate audiobook for the same ID. Its favorite survived activity recreation and could be removed from Favorites. This fixture tests the library callbacks. Real rendering, process death, import during speech and the complete [library journey](../ui-runbook.md#pdf-library-actions-pdf7) remain device checks.

Extend the cover grid with recent books, favorites, progress and explicit Read, Listen and Generate audiobook actions. Keep one entry per device book as a private session becomes a validated device bundle. Keep Scribe and range identities separate.

- [ ] Persist browsing position independently of the last audible passage. Reopen both correctly after process death. Map to chapter and sentence or timing only on a verified match.
- [ ] Publish a complete manifest atomically. Test duplicate picks, changed bytes at the same URI, interrupted generation and retry. Keep live speech uninterrupted during preparation.
- [ ] Exercise switching Original and Text views, partially generated books and recorded playback. Confirm omitted originals, EPUB and previous library entries still work.

### [~] [PDF8](https://github.com/Zyxavy/Auloud/issues/91) Save PDF highlights, notes and bookmarks and search offline

Depends on PDF4, PDF7.

WP27 adds [original PDF marks and search](../06-PlayerDesign.md#original-pdf-marks-and-search-pdf8). On 2026-12-27 Core and Full passed the 10 handoff, 10 mark and 11 search JVM tests per flavor. The isolated Core reader suite passed 11/11 on the SM-T500 with Android 12 after changing the narrow-toolbar test to scroll by less than a viewport. It saved a green highlight with a note on page 7, recreated the activity, edited and removed it, and searched from page 7 to 9 and back. The [remaining manual checks](../ui-runbook.md#original-page-marks-and-search-pdf8) include TalkBack and real generation.

Extend existing marks with page and text anchors, multiple colors and editable notes. Keep annotations local and distinct from the moving speech highlight. Index text incrementally with visible search progress.

- [ ] Save, reopen, edit and remove marks across zoom, rotation, restart, cache eviction and generation. Show unresolved marks safely if source content changes.
- [ ] Search from any page, cancel, resume indexing and jump back from a result without moving audio. Offer an explicit play action. Distinguish incomplete results from no matches.
- [ ] Check contrast, large type, TalkBack labels and touch targets. Verify a mark remains visible when speech passes over it and the source file stays unchanged.

### [~] [PDF9](https://github.com/Zyxavy/Auloud/issues/92) Verify PDF performance, compatibility and screen-off endurance

Depends on PDF6, PDF7, PDF8.

WP28 recorded the [unlocked tablet results](../perf/player-pdf9.md). Core and Full passed 11 reader tests each. The 600-jump run stayed within its cache budget. A cancelled import left a speech collector running. Releasing it on unpublished outcomes fixed the 60-second timeout and the 1,000-page preview test passed ten repeated trials. Physical lock and endurance were deferred. API 24, captured audio, first legible paint and the complete manual journey remain open.

Repeat PDF1 on release builds and document results in docs/perf and the device test log. Update the Player design and UI runbook with the supported journeys, limitations and recovery steps.

- [ ] Run full Player verification. Cover Core System TTS and Full with an installed offline voice, API 24 compatibility and Tab A7 Android 12. Identify emulated versus physical results.
- [ ] Report first-page and first-audio distributions, cache bounds, memory trends, page transitions and the PDF6 endurance evidence. Investigate missed targets before closure.
- [ ] Exercise a 1,000-page jump, selection, lock, unlock, annotate, generate and reopen journey. Recheck existing EPUB, recorded, partial, source-omitted and malformed inputs. Leave untested device checks open.

## Evidence and release criteria

Use the [workflow](../agent-workflow.md) and [UI runbook](../ui-runbook.md). Run `.\scripts\verify.ps1 player -Quick` for focused iterations and `.\scripts\verify.ps1 player` for implementation sign-off. Extend PdfReaderTest, PdfRenderSizeTest and PdfStructureTest with fixture and service tests. Attach the commit, build flavor, device, Android version, voice, storage provider and raw trials to each report.

Proposed targets for the Galaxy Tab A7 SM-T500 on Android 12 follow. PDF1 establishes the baseline. Report misses and their causes. Never mark a device result from JVM or emulator evidence.

| Measure | Procedure and target |
| --- | --- |
| Open | For each local text fixture run ten fresh picks and ten reopens separately. Median from picker result or library tap to a legible requested page under 1 second. Report p95, worst case and slow-provider copy time separately. |
| Listen | Ten starts per voice at early and late sentences. Warm median under 2 seconds from confirmation to audible output. Record cold voice cost separately. Verify with a numbered passage and captured audio, including synthesis and buffering. |
| Memory and rendering | Repeat the same 100 forward and backward jumps three times. Record peak and settled PSS, cache bytes, open handles, frame times and cancellation. Require bounded caches, no accumulating handles, no memory failures and no rendering while hidden. |
| Screen off | On battery, log start and end charge, engine, power settings and timestamps. Use short numbered pages for boundary tests. Run two hours continuously with the screen locked. Compare the audible sequence with expected order and check the highlighted sentence on unlock. Exercise interruptions separately. |
| Compatibility | Cover API 24, Tab A7 and a current Android emulator. Record Tab E low-memory checks when hardware is available. Use self-made or public-domain material only. |

## Follow-up scope

Consider offline OCR for scans, user-defined reading regions for complex columns, table and equation narration, and richer Scribe voice alignment after the text-PDF journey passes. Keep multi-voice production on the PC. Revisit any portable annotation format through a separate spec decision.
