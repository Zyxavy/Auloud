# V4 Redesign: Player and Scribe UI (Tauri app)

Status: approved 2026-12-03; RD0 to RD11 and RD14 done (RD12 and RD13 superseded); TalkBack order, landscape, phone width and screen-off playback still need the owner. Source: device feedback 2026-11-30 (`logs/device-test-feedback-2026-11-30.md`, "Redesign"). Product record: `PRODUCT.md` (written 2026-11-30 through `/impeccable` init).

## Goal
A first-time, non-technical user can import a book, start listening and find their way around the Player and Scribe UI without help. Both apps get a coherent visual world with first-class light and dark themes, clear icons, and settings and actions grouped by task. The work must not regress screen-off playback, resume or memory use on the Tab E.

## Owner answers that shape this plan
- Audience: public release, so onboarding, empty states and plain copy matter.
- Main use: listening with the screen off, so the book screen leads with playback and the reader is secondary.
- Scope: the Player and the Scribe desktop app. Scribe is now the Tauri 2 app (D-222, `docs/plans/V4-TauriShell.md`), not the egui `scribe-rs/scribe-ui`; RD0 covers both apps and the Scribe screens are styled in the Tauri plan's styling task after the owner approves DESIGN.md.

## Constraints
- Player: `minSdk 24`, no Dynamic Color (it needs API 31). Use static light and dark schemes, with a reader-only sepia option. Material 3 components and color roles, sp type, 48 dp targets, and system Back works everywhere (already true after the 2026-11-30 Back fixes).
- Tab E performance: no blur, no heavy shadows, short Material motion that honors "Remove animations", and one chapter of text in memory.
- No new dependencies without owner approval (AGENTS.md rule 4). Each WP that wants one stops and asks.
- No bundle-format change. No product logic in Rust (Scribe UI stays a client of the Python helper).
- `core` stays Apache-2.0-compatible. Icons and fonts need a compatible license, recorded in `08-Licenses.md`.

## Owner decisions (2026-11-30)
- Navigation: add `androidx.navigation:navigation-compose` (owner-approved). Check its current docs for minSdk 24 and license, and log it in `08-Licenses.md`, when RD4 adds it.
- Icons: vendor only the Material Symbols the app needs as vector drawables. No icon dependency.
- Brand (logo, icon, color): to be decided in RD0.
- Reader themes: Light, Dark and Sepia.

## Original questions
1. Navigation: add `androidx.navigation:navigation-compose` (Apache-2.0, BOM-pinned) or keep the hand-rolled screen switch in `MainActivity`? Recommendation: keep the switch for RD1 to RD3 and decide at RD4, when the shell needs a rail.
2. Icons: `material-icons-core` is approved and small. The extended set is a large artifact and relies on R8 to strip unused icons. Recommendation: vendor only the 20 to 30 Material Symbols needed as vector drawables (Apache-2.0), with no new dependency.
3. Brand: is there a logo, app icon or color the owner wants kept? If not, RD0 creates them.
4. Reader themes: light, dark and sepia, or only follow the system?

## Work packages
Each WP is one commit (`RDn: summary`), tested before it is ticked. The device checks listed under each WP are for the owner on the Tab E.

### RD0: Visual world and DESIGN.md (design only, no app code)
- Run `/impeccable` new-work for a replacement world (`reference/new-work-world.md`). The current UI is the anti-reference. Lock one direction with the owner on the decision page.
- Output: `DESIGN.md` with color roles for light, dark and sepia, the type scale, shape, spacing, iconography, motion and component rules for both apps. Also produce the app icon concept.
- Gate: the owner approves DESIGN.md. No RD1+ work before that.

### RD1: Player theme foundation
- Status: done (cd9a793, b99825e).
- Add an `AuloudTheme` composable (light and dark `ColorScheme`, `Typography`, `Shapes` from DESIGN.md). It replaces the bare `MaterialTheme {}` at `MainActivity.kt:151`.
- Theme preference with System, Light and Dark choices (in `PrefsTtsStore`-style SharedPreferences, or the existing settings store), set in Settings.
- Replace hard-coded colors and sizes with roles. Grep for `Color(0x`, raw `.sp` and `.dp` text sizes.
- Tests: a unit test for the preference store and the scheme selection.
- Device: `adb shell cmd uimode night yes/no` screenshots of every screen.

### RD2: Shared building blocks
- Status: done (94b9a1f, 2da3223, 2fce01a).
- A top app bar with a back arrow, title and actions, a section header, a list row with icon, label and supporting text, an empty state and a status chip, built from Material 3 components in one `ui/` package.
- An icon set per open question 2.
- Swap the text-only top rows (`ReaderScreen`, `ChapterListScreen`, `SettingsScreen`, `ReceiveScreen`, `LicensesScreen`, `PartialBookScreen`) to the shared app bar. Behavior is unchanged.
- Tests: the existing UI-logic tests stay green. Add one Compose preview per block.

### RD3: Library
- Status: done (cc126d3, 713e651).
- A cover grid on tablet and a list on phone, with title, author, a progress bar and a status chip (rendered, partial, live). A clear empty state: "Add your first book" with Import EPUB, Copy a bundle and Receive over Wi-Fi.
- One FAB, "Add book", that opens a sheet with those three sources. Today they are separate buttons.
- Device: a library with 50+ books stays smooth on the Tab E.

### RD4: App shell and navigation
- Status: done (a51b79f, 3c58afe).
Decision on open question 1: add `androidx.navigation:navigation-compose` (owner-approved 2026-11-30). Pin the 2.8.x line, which matches Compose BOM 2024.09.00 (Compose 1.7); 2.9 needs a newer Compose. Before adding it, check its current docs (Context7) for minSdk (21 expected) and license (Apache-2.0), then record it in the `libs.versions.toml` header comment, `docs/08-Licenses.md` and a `DECISIONS.md` entry.

**Routes.** One `NavHost` in `MainActivity` replaces the `if/else` screen switch at `MainActivity.kt:181`. Plain string routes:
- `library` (start destination), `book/{bookId}`, `settings`, `receive`, and `spike` (registered only when `BuildConfig.DEBUG`).
- The import screen stays an overlay above the `NavHost` while `importState != Idle`, with its current BackHandler (Back is ignored while an import runs).
- The back stack replaces `LibraryViewModel.selectedBookId`, `onBookSelected` and `clearSelection`: a library tap navigates to `book/{id}`. Delete the old selection state and update the tests that use it. If the book id is no longer in the library (deleted, folder gone), the book route pops back to `library`.
- Leaving `receive` by any path (Back, app bar Back, tab switch) still calls `receiveViewModel.stop()`: use a `DisposableEffect` in the route, not only the BackHandler.

**Rail and bar.** Three destinations: Library, Now playing, Settings.
- Width under 600 dp: a Material 3 `NavigationBar` at the bottom. 600 dp and up: a `NavigationRail` on the left (DESIGN.md: compact gets the bar, the Tab E in landscape is expanded; medium follows Material and gets the rail). Put the rule in one pure function next to `libraryLayoutFor` (`navChromeFor(widthDp)`), reusing `GRID_BREAKPOINT_DP`.
- Shown on `library`, `book/{id}` and `settings`. Hidden on `receive`, `spike` and while the import overlay is up.
- Tab switches pop up to `library` with `launchSingleTop`. No `saveState`/`restoreState`: the book screen already reconnects to the service at the saved spot.
- "Now playing" opens `book/{id}` for the book loaded in the playback service. It is selected while a book route is on top, and disabled (not hidden, so the bar does not jump) when no book is loaded and none is open.
- Icons: vendor the Material Symbols Outlined drawables the bar needs (Library, Now playing, Settings; `ic_settings` and `ic_menu_book` exist) plus `ic_play_arrow`, `ic_pause` and `ic_more_vert`. Labels always visible.

**Now playing bar (mini player).** On the Library, above the bottom bar (or at the bottom of the content on the rail layout), while the playback service has a book loaded:
- Cover thumbnail, book title, chapter title, the On air chip only while audio plays (DESIGN.md "The lamp"), and a 48 dp play/pause button. Tapping the bar opens that book; the button toggles playback without leaving the Library.
- Which book is loaded: the service already tracks `loadedBookId` (`PlaybackService.kt`). Publish it through a same-process monitor in the `StreamSidMonitor` / `SleepTimerMonitor` style, as a `StateFlow<String?>` so Compose can observe it, set when a load succeeds and cleared in `abandonLoadedBook` and on service destroy. No IPC and no new session commands.
- The shell connects a `PlaybackController` for the bar only while that monitor holds a book id and the Library is showing, and releases it when either stops being true. It must never bind or start the service when nothing is loaded.
- The library card or row of the loaded book also shows the On air chip while it plays.

**Library delete button (tablet run, 2026-12-03).** The delete icon sits under each cover in the grid and at the end of each list row, as a loose button. Replace it with one `ic_more_vert` overflow button (48 dp target, content description "More options for <title>") that opens a `DropdownMenu` with "Delete". On the grid it overlays the cover's top-end corner (a 48 dp target, the icon on an opaque round surfaceContainerHigh ground, onSurface tint, no transparency or shadow), so the title and author keep the full 120 dp width; on the list it replaces the trailing icon. The existing delete confirm dialog stays. Long-press is not added (DESIGN.md: never the only way to an action).

**Back.** System Back on `book`, `settings` and `receive` returns to the previous entry (normally `library`); Back on `library` leaves the app as now. Nested BackHandlers inside `BookScreen` (chapter list, hub reader, voices) are registered later and still win; keep them. Settings and Receive keep their app bar Back (RD2).

**Tests.**
- Unit: `navChromeFor` at 599 and 600 dp; the Now playing enabled and target rule as a pure function of (loaded book id, open book id); the monitor sets and clears.
- The existing tests stay green, with the `selectedBookId` ones moved or deleted along with that state (RenderHubRoutingTest, ReaderModesTest and the LibraryViewModel tests).
- `:app:testCoreDebugUnitTest :app:testFullDebugUnitTest`, both lint tasks and both release assembles pass.

**Needs device test (owner):** screen-off playback after leaving the book for the Library, then returning through the bar; Back through book, Library and exit; rail in landscape and bar in portrait; that the bar does not start the service on a fresh launch.

### RD5: Book screen, listen first
- Status: done (RD5a 7a93dc7, RD5b 6fe8649, RD5c 2cf28cd, RD5d a3edea2, RD5e docs). Device checks are still open.
- Step-by-step plan: `docs/plans/V4-Redesign-RD5-RD6.md` (RD5a to RD5e). Summary: a shared player pane (cover, chapter rail, time left, big play, 30 s skips, speed, sleep and Voices chips), a "Read along" switch that replaces the three reading modes and shows the reader beside (wide) or under (narrow) the player, and a listen-first landing for unrendered and partial books with "Make audiobook" in a sheet.
- RD5a also fixes the two leftovers from the RD4 tablet run: On air replaces the status chip on a playing book's card, and the card menu opens over its own cover.
- Tests: the existing `BookScreen` routing tests (RenderHubRoutingTest, ReaderModesTest) stay green.

### RD6: Reader
- Status: done (RD6a 381f8ba, RD6b 7f07436, RD6c b74a969, RD6d 0b619d3, RD6e 7742e0d, RD6f docs; fix 8115ab6: Jump on the Play from here bar did not play, text-option switches had no label). Tablet checks passed 2026-12-05 in portrait: text options apply at once and persist, sepia, Play from here (Jump, Cancel, Back) on rendered and live-voice books, speaker cues on the multi-voice fixture. Not checked: landscape, TalkBack, phone width.
- RD6d frame numbers: before RD6d not measured. After, debug build, War and Peace live voice at 1.5x, about 94 s: 62 frames, 34 janky (55%), p50 25 ms, p90 61 ms. Only 62 frames in 94 s, so most of the window was idle and the percentage is noisy; remeasure on a release build with a rendered book before treating it as a regression.
- Step-by-step plan: `docs/plans/V4-Redesign-RD5-RD6.md` (RD6a to RD6f). Summary: Source Serif 4 at 18/29 sp with a 34 em measure, light/dark/sepia reader colors, a text-options sheet (size, spacing, sepia, speaker names, dialogue color), a "Play from here?" bar instead of the Jump dialog, the two jank fixes measured with `dumpsys gfxinfo`, and speaker cues for multi-voice books.
- RD1 already added `CueTextStyle`, `ReaderTextStyle` and the cue and highlight colors (`LocalAuloudExtraColors`) in `ui/theme`.

### RD7: Import flow
- Status: done (RD7a 3198c3a, RD7b dd84e94).
- Step-by-step plan: `docs/plans/V4-Redesign-RD7-RD14.md`.
- Show the result summary first: title, chapters, words and Done. "Dropped during cleaning" and "Warnings" move into collapsed sections. This is the full version of the 2026-11-30 Done-button fix.
- Show progress with chapter names, the silence line (OPEN4) and Cancel, restyled.

### RD8: Settings regrouped
- Status: done (RD8a 0e52f17, RD8b 782b2fa, label fix 7997001).
- Step-by-step plan: `docs/plans/V4-Redesign-RD7-RD14.md`.
- Sections: Playback (speed, sleep default, battery help), Reading (font, theme, dialogue marking), Voices (Choose voices plus the D-220 voice-app links), Library and storage (watch folders, Wi-Fi receive), About (licenses, version).
- Developer-only items (beep check, spike screen) stay behind `BuildConfig.DEBUG` in their own section.
- Remove developer wording the tablet run (2026-12-03) still showed in Settings: "Reader preview (RA4)" and "Temporary look-check of the real reader. Wired to playback in RA7." Use plain labels (for example "Reader preview" / "Check the reader look without playing a book"), and grep Settings for other WP or slice codes in user-visible strings.

### RD9: Voices and render screens
- Status: done (RD9a 5ddb85c, RD9b 280b571, dde5985, ff6c2fa).
- Step-by-step plan: `docs/plans/V4-Redesign-RD7-RD14.md`.
- Voice audition: voice cards with a preview button, the narrator and dialogue roles shown plainly, and the engine name in secondary text.
- Render panel: plain-language progress ("Making audio: chapter 3 of 40, about 2 h left"), with pause, resume and cancel.

### RD10: First run and empty states
- Status: done (RD10a 616207f, RD10b 4b16411, ea64370).
- Step-by-step plan: `docs/plans/V4-Redesign-RD7-RD14.md`.
- First launch: a short welcome screen, then pick or create the books folder, then the battery-optimization prompt (the existing P9 logic) with one sentence explaining why.
- Each screen gets empty and error states in plain language (PRODUCT.md principle 5). No jargon such as bundle, sid or spool in user-facing copy.

### RD11: Accessibility pass
- Status: done (RD11a 2562ed3, fixes 43afdff). Font scale 1.3 checked on the tablet 2026-12-05 (no clipping after 43afdff; cover title fix confirmed on Library). TalkBack order needs the owner.
- Step-by-step plan: `docs/plans/V4-Redesign-RD7-RD14.md`.
- 48 dp targets, `contentDescription` on every icon button, a 1.3 font-scale check, a contrast check of every role pair in all three themes, and TalkBack reading order on the player and reader.
- Device: screenshots at `font_scale 1.3`, then restore the setting.

### RD12: Scribe UI theme
- Superseded by `docs/plans/V4-TauriShell.md` (D-222). RD0 (DESIGN.md) now covers the Player and the Tauri Scribe app; the Scribe screens get styled in the Tauri plan's styling task after the owner approves DESIGN.md. The text below is kept for history.
- Map DESIGN.md to egui `Visuals` for light and dark, and follow the Windows app theme. The Source Serif 4 titles stay if DESIGN.md keeps them.
- Shared widgets in `scribe-ui/src/components.rs`: section headers, status pills and primary and secondary buttons.
- Tests: `cargo test`, `cargo clippy --workspace --all-targets -D warnings`.

### RD13: Scribe UI flow
- Superseded by `docs/plans/V4-TauriShell.md` (D-222). The text below is kept for history.
- One left rail with the steps in workflow order: Books, Cast, Render, Validate, Send to tablet. Show the current book's step state (draft, cast reviewed, rendered, valid, sent).
- Send to tablet: show the paired tablet and the transfer progress, with a plain error when the tablet receiver is not open.
- No logic moves into Rust: state comes from the helper API (`docs/api.md`).

### RD14: Verification and docs
- Status: done. RD14a screenshot set taken 2026-12-05 (light and dark, portrait, font scale 1.3; kept out of the repo, import summary skipped). RD14b review fixes 642d893 with owner taste calls in `docs/design/RD14-review.md`. RD14c docs cd5bbb6.
- Step-by-step plan: `docs/plans/V4-Redesign-RD7-RD14.md`.
- Player: screenshots of every screen in light and dark at 1.0 and 1.3 font scale, from the Tab E (`adb exec-out screencap -p`). Run `/impeccable critique` and `/impeccable audit` against DESIGN.md.
- Scribe UI: window screenshots in light and dark.
- Update `06-PlayerDesign.md` section 6 (Screens), `05-ScribeDesign.md`, `ui-runbook.md` and `DECISIONS.md` (the world choice, plus any approved dependency).

## Order and parallelism
RD0 comes first and is a gate. Then RD1 can start, followed by RD2 (RD12 and RD13 are superseded). RD3 to RD10 follow and are independent once RD2 lands, except that RD4 comes before RD5. RD11 and RD14 come last.

## Out of scope
New features, new TTS engines, a book store, cloud sync, iOS (see `V5-iOS-support.md`), and Scribe backend changes.

## Needs device test (owner)
Theme switching, scroll and highlight smoothness, font scale, TalkBack, screen-off playback after the shell change (RD4 and RD5), and battery over a long listening session.
