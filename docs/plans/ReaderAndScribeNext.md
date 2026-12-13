# Reader and Scribe next work packages

**Status:** Implementation and the frame-size benchmark merged in PR #46. The owner reported that Player device acceptance passed on 2026-12-09. The local speaker suggestion pilot and recorded-audio timing spike are complete. Desktop suggestion review is opt-in. Player imports recorded word timings into a private cache under D-242. Work one package at a time. Keep the bundle contract unchanged for the work below. If a package needs new portable metadata or an ambiguous spec interpretation, ask for approval, then update the spec and decision log before implementation. Keep Player offline apart from its existing LAN receiver, keep `minSdk 24`, and load one chapter's JSON at a time. Use the current dependencies until the owner approves any addition.

## Order of work

| Start order | Package | Outcome |
| --- | --- | --- |
| 1 | WP1 Live voice controls | Previous and next sentence in the shared player controls. |
| 2 | WP2 Player PDF import | Verify the existing import end to end and fix failures found in supported PDFs. |
| 3 | WP3 Reader scroll and paged text | One reading position across continuous scrolling and page turns. |
| 4 | WP4 Bookmarks and saved highlights | Save, reopen and delete marks across Reader layouts. |
| 5 | WP5 Original PDF pages | Read the source PDF with fixed page navigation and page-level follow where mapped. |
| 6 | WP6 Original EPUB layout | Prove source-to-reader mapping and offer an offline publisher-layout view. |
| 7 | WP7 Spoken-word highlighting | Prove exact ranges for live Android voices and scope aligned timings for recorded audio. |
| 8 | WP8 Optional local LLM attribution | Compare local suggestions with a corrected rule baseline and expose approved suggestions for review. |
| 9 | WP9 Render batching benchmark | Measure bounded worker scheduling and adopt a change only if it passes the performance and audio gates. |
| 10 | WP10 Favorite Player voices | Star a voice and find it at the top of the voice menus. |
| 11 | WP11 Cast resolution | Render and review resolve the same draft sentences. |
| 12 | WP12 Reader navigation | A chapter-scoped position governs saved marks, restoration, and audio follow. |
| 13 | WP13 Desktop Books refresh | List and detail refreshes reject stale responses in the same module. |

WP8 and WP9 can move earlier if Scribe is the priority. WP8 depends on casting CA9-3. WP9 has no Player dependency. WP3 defines the location that WP4 to WP7 reuse. WP5 and WP6 each have their own source-location mapping gate.

## WP1 Live voice controls

- Reuse `ListenPane`, `PlaybackController`, and the existing `StreamSession` sentence seek. In a live chapter, show Previous sentence and Next sentence with accessible names. Recorded chapters retain their 30-second skips. Keep media-session chapter navigation separate.
- Resolve the target from the active book and chapter, using the latest spoken or pending sentence. Keep the current play or pause intent, replace any queued speech from the old position, and ignore callbacks from superseded seeks. Disable a direction at the corresponding chapter edge. Use the existing chapter navigation to leave the chapter.
- **Done when** first and last sentence boundaries, rapid taps, pause and resume, switching books, and partial books moving between recorded and live chapters pass targeted tests and both Player builds. Needs device test on the Tab A7 with Android voices, including screen-off resume and notification controls.

## WP2 Player PDF import

- Start with `ImportLauncher`, `IngestPipeline.importPdf`, `PdfText`, and `PdfStructure`. The picker already accepts PDF and the importer creates a text-based book with the source PDF retained. Exercise it through **Add book** in both flavors. Keep current import limits and report a clear outcome for duplicates, scanned-only PDFs, locked PDFs, insufficient space, and cancellation.
- Use a self-made text-layer PDF with multiple page ranges, a scanned-only PDF, and malformed and password-protected inputs. Verify that a successful import opens, reads, resumes, and supports live or rendered audio through the existing flow. Verify that a failed or cancelled import leaves no visible duplicate or unfinished book. Fix failures where reproduced. Scanned-PDF OCR is a separate proposal.
- **Done when** the importer regression tests pass, both flavors build, and the owner records a fresh import on the Tab A7 and an API 24 check. Use the results to choose fixtures for WP5. See [D-172 and later PDF fixes](../DECISIONS.md#d-172-on-device-pdf-import-with-pdfbox-android).

## WP3 Scroll and paged text

- Interpret scroll and page view as continuous scrolling or discrete pages for reflowable Reader text, plus a separate Original view for source formatting in WP5 and WP6. Default to today's scrolling Reader. Add explicit page navigation that works by touch, keyboard and TalkBack. Keep the Reader options and read-along controls available in both text layouts.
- Reuse chapter and sentence IDs as the durable location. Add an intra-sentence offset when a sentence can span pages. Derive page breaks from measured text for the current viewport and text options, one chapter at a time. Store the reading anchor instead of a generated page number. Restore it across layout changes, rotation, font changes and app restarts.
- Keep manual navigation detached from playback until **Back to now** or an explicit seek. With follow enabled, turn only when the spoken anchor leaves the visible page. Tapping a sentence still uses **Play from here?**. Reuse the same progress and controller paths in both modes.
- **Done when** tests cover split paragraphs and long sentences, stable restoration, detached follow, page boundaries and chapter changes. Needs device test of a long chapter on the Tab A7, plus API 24 for large-text layout and memory. Compare reading and playback responsiveness with the existing scroll view.

## WP4 Bookmarks and saved highlights

- Use a local Room migration that preserves the current library and progress. Key marks to the bundle ID and chapter. Store bookmarks at a text anchor and highlights as a selected range with sentence IDs and offsets. Keep enough text context to detect drift after a rebuild. Add, list, open and delete marks for the current book using the same actions in Scroll and Page views.
- Start with text selection within a chapter. Load just the active chapter to resolve marks. If a saved range no longer matches after a replacement, keep it visible in the marks list and identify it as unresolved. Original views can open a text mark at a mapped location and can show the saved highlight only when its full range maps reliably.
- **Done when** migration, restart persistence, audio re-render, text-changing re-import, overlapping selections, and deletion are tested. Verify TalkBack actions and that saved highlights remain distinguishable from the current spoken word or sentence. Marks stay in the Player database for this package.

## WP5 Original PDF pages

- Add Original view to PDF books with a readable source. Reuse `source/book.pdf` via `BundleStorage` and use the platform renderer with one open page and a bounded bitmap. Open a seekable descriptor where possible. For providers that supply only streams, prototype a size-bounded private temporary copy with cleanup and storage-loss handling. Check Android's isolation guidance before enabling rendering of arbitrary imported files. [Android PdfRenderer](https://developer.android.com/reference/android/graphics/pdf/PdfRenderer)
- Offer page turns and vertical scrolling of fixed pages with page number and zoom. Use the existing PDF `pages` timing marks for rendered audio and sentence page indices when present for live and text anchors. A manual page turn detaches follow. If mapping is absent, allow manual PDF navigation and keep synced read-along available in Text view. Snap back to the mapped location when the user switches layouts or chooses **Back to now**. A PDF page seek uses the first mapped sentence or existing timed page mark.
- **Done when** device tests cover Player-imported and Scribe-made PDFs, older page-only bundles, mixed or missing page mapping, missing sources, non-seekable SAF providers, and repeated zoom and page turns on API 24 and Tab A7. Unrendered PDFs use a mapping only when the current bundle supplies one. See [bundle PDF contract](../03-BundleSpec.md#5-chapter-file-pdf-books) and [D-046](../DECISIONS.md#d-046-page-view-deferred-to-v11-as-a-reader-option).

## WP6 Original EPUB layout

- Spike a reader over the retained `source/book.epub` using the existing container and spine handling. Start with local XHTML, publisher styles, and packaged images and fonts. Prove a bounded, one-spine-item view with external resource loads, scripts and active publisher content disabled. Test a reflowable book, an illustrated book and a fixed-layout EPUB to establish the supported fidelity. Document unsupported features and keep a Text view available.
- Match visible source text to Reader sentence anchors within the current section. Test punctuation normalization, split chapters, repeated text, and Scribe range bundles. Use verified matches for switching layouts, following audio, and opening marks. Avoid guessing by spine index when extraction changed chapter boundaries. When a match fails, offer manual navigation in Original view and synced reading in Text view. If the match rate makes switching unreliable, report the examples and ask about a source-location contract before ship work.
- **Done when** local images and styles display offline, navigation and positioning pass on representative open fixtures, and device memory stays bounded on API 24 and Tab A7. Choose the rendering approach after this spike. Any dependency proposal needs separate approval and an API 24 and license check.

## WP7 Spoken-word highlighting

- **Recorded-audio spike:** Final-audio alignment timed 111/157 sentences on two validated novel chapters. The controlled MP3 and AAC samples had a 15 ms median on the accepted manual marks. Kokoro durations are available at synthesis time. The owner approved separate timing files and a private cache. See the [import runbook](../ui-runbook.md#recorded-word-highlighting). Broader annotated samples remain useful. [Measurements and storage proposal](../perf/recorded-word-alignment-2026-12-09.md)
- Spike the live Android TTS path first in `StreamTtsDriver`, which uses `speak`. On API 26+, `onRangeStart` is available when the engine supplies range events. Validate offsets against the actual utterance and map them back to visible text. Tie every range to the current book, chapter, sentence and utterance. Discard late events after seek, pause or chapter change. Use the existing sentence highlight on API 24, with unsupported engines, and where text mapping is ambiguous. [Android utterance callbacks](https://developer.android.com/reference/android/speech/tts/UtteranceProgressListener#onRangeStart(java.lang.String,int,int,int))
- Rendered MP3 and AAC bundles currently carry sentence timings. Run a separate alignment spike for recorded audio and other engines. Use trustworthy engine timing where available or benchmark aligning the known transcript to the final audio. Measure word onsets against manually checked examples with punctuation, abbreviations and voice changes. After a passing spike, map validated word ranges against the playback clock, invalidate them when the audio or transcript changes, and fall back to sentence sync when timing is missing or uncertain. Propose a local timing cache or request a spec decision for portable timing before committing to a format. Keep fixed PDF view page-synced unless a later spike proves geometric word mapping.
- **Done when** fake callbacks cover ranges, stale events, speed changes and transitions. Live device evidence records which voices supply events. API 24 uses sentence sync for live TTS. Recorded-audio work requires a measured feasibility result and an approved storage design before implementation, followed by seek, speed and re-render checks in both text layouts.

## WP8 Optional local LLM attribution

- **Pilot result:** Qwen2.5 3B found 19 fixes among 115 proposed edits, with no abstentions and an eligible cast ceiling of 48/133. The [follow-up study](../perf/local-speaker-review-2026-12-13.md) supports keeping desktop review opt-in with explicit approval per quote. [Results and reproduction](../perf/local-speaker-suggestions-2026-12-09.md)
- Fix and rerun CA9-3 first to align the evaluation harness with the production dialogue parser. Use the corrected Crime and Punishment and Pride and Prejudice gold baselines and identify low-confidence quotes that have usable cast candidates. Keep evaluation public-domain and report per-book accuracy, high-confidence precision, suggestion coverage, abstentions, latency and manual corrections needed. [Casting plan](V4-Casting.md#ca9-3-fix-continuation-marking-in-the-eval-harness-routine-sonnet)
- Prototype in the Python Scribe library with explicit opt-in, a user-installed local Ollama model, bounded context and a timeout. Require local inference with cloud disabled, a loopback connection without proxies or redirects, and an installed model check before passing book text. Send nearby dialogue and allowed cast IDs. Accept only a validated candidate ID or abstention. Treat book text as input data and expose suggestions without altering high-confidence rule results or manual overrides. [Ollama structured outputs](https://docs.ollama.com/capabilities/structured-outputs) · [Ollama local settings](https://docs.ollama.com/faq)
- First ship candidate is a reviewable suggestion. Accepting it writes through the existing override path and invalidates only affected render work as that path does today. Start with a CLI evaluation command. Add desktop controls via the Python helper after CA10 defines the review workflow and any API contract. Unavailable, invalid, cancelled, or timed-out model calls leave the current rule result usable, with a clear status.
- **Done when** the owner can review measured gains against the corrected rules-only baseline, with no regressions to high-confidence or manual results. Tests cover disabled mode, local-only validation, malformed replies, cancellation, and acceptance through the override path. The same input without opt-in follows the existing rules-only flow.

## WP9 Render batching benchmark

- Measure the existing Rust worker frame size and scheduling, keeping one synthesis call and one cache entry per sentence. D-216 rejected joining several sentences into one Kokoro call after it slowed synthesis, changed pacing and cut speech. Reopening that design requires changed model evidence and owner agreement. The existing worker protocol already batches sentence jobs and D-218 controls automatic worker selection. [Render decisions D-216 to D-218](../DECISIONS.md#d-216-multi-sentence-calls-are-rejected-two-render-processes-with-four-threads-each-is-the-lever) · [Worker protocol](../15-OrchestratorProtocol.md)
- Compare the current default frame size of 32 with 8, 16 and 64 on identical public-domain input, first with the current fixed worker layout to isolate frame size. Repeat with cold and warm caches, a chapter with varied sentence lengths, and pause/resume. Include the reference RTX 4050 setup and CPU or constrained-VRAM fallback. Record wall time, RTF, GPU memory, peak process memory, cancellation delay, cache reuse, output order, timing, and audible sentence boundaries. Keep results reproducible across repeated runs and record which packaged app or CLI path actually ran.
- **Done when** results show whether a scheduling change is worthwhile. Proposed shipping bar is at least 10% lower median cold-cache wall time on the target GPU, with valid and equivalent sentence audio and timings, unchanged cache identity, and no material regression in memory, cancellation, or warm-cache time. Keep today's defaults if the gate fails. Verify pause/resume and existing Python fallback if a change passes.

## WP10 Favorite Player voices

- Add a star beside installed voices in Settings, book voice settings, and the comparison picker. Put the star next to the preview button as well so it can be saved after previewing. Store favorites by namespaced voice ID in Player settings. List available favorites first, preserving the usual order within each group.
- Check that adding and removing a favorite persists across reopening, and that it does not apply a voice to a role or mark a chapter stale. Needs device test with a long Google TTS voice list and TalkBack.

## Architecture follow-ups

- **WP11:** Preserve the rule replay and the quote picker’s existing first-sentence field. Resolve draft sentences through the Python Cast module and show every resolved role on a mixed-role quote. Compare review and render planning on a multi-sentence quote, and verify the affected quote count for speed and override edits.
- **WP12:** Make explicit anchors outrank layout restoration, and keep delayed reading positions scoped to the chapter that emitted them. Preserve live tap behavior and the rendered playback clock. Exercise repeated sids across chapter changes and the priority of saved marks over layout restoration.
- **WP13:** Give Books refresh one owner for request ordering. Keep focus in the view, and verify out-of-order detail responses and removal during polling in the desktop flow.

## Verification and closeout

For each implementation package, run the affected build and unit tests and record results in `docs/test-log.md`. Player packages need both flavors' unit tests and build checks, plus lint for affected Android code. Python Scribe packages need the Python suite and bundle validation where applicable. Run Rust and frontend checks when those surfaces change. Keep device acceptance open for the owner. Record accepted policy, API or format decisions in the relevant contract and decision log. Commit one package at a time.

## First book and everyday reading

| Package | Outcome | Acceptance check |
| --- | --- | --- |
| WP14 Scene preview | Open a quote in context, hear a short passage with the saved cast, and see which chapters a cast edit affects. | Verify actual voices and speeds on a sample, confirm the preview leaves existing renders alone, and exercise quote review in the desktop UI. |
| WP15 Continue | Open the most recent available book from the Library at its saved chapter and mode. | Cover a reading and playback save across restart, a missing book, and return to Library after a newer session. Screen-off and layout transitions need a tablet check. |
| WP16 First book and resend | Play a sample once the verified models are ready. Distinguish a new transfer, an update, and an identical bundle in both apps. | Exercise all transfer outcomes and confirm a replaced bundle retains the existing progress and marks. Clean Windows install and Wi-Fi resend need a device walkthrough. |
| WP17 Find in Book | Search text offline, show the chapter and passage, and open a result without seeking active audio. | Cover book-wide search, absent text, large chapters, chapter-relative sentence IDs, and the explicit play-from-here action. |
| WP18 Experimental live dialogue voices | Switch between the default Narrator + Dialogue and a live mode with separate Male Dialogue and Female Dialogue voices. | Check saved settings, offline voice selection, explicit speech tags, and fallback for ambiguous quotes or unavailable voices. Compare startup, gaps, memory, and attribution on the Tab A7. |
| WP19 Voice search | Search the voice choices in Settings, book voice settings, and voice comparison. | Open a picker, type a name or code, choose a match, and check favorites and empty results. |
| WP20 Android permissions and playback | Keep the library usable after notification denial and report refused playback starts. | Deny notifications on Android 13 or later, reopen twice, and import a book. Exercise the API 24 permission logic in JVM tests. |
