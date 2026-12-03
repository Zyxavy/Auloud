# V4 Redesign: RD5 and RD6 implementation plan

Status: written 2026-12-03, not started. Parent plan: `docs/plans/V4-Redesign.md` (RD5 Book screen, RD6 Reader). Design source: `DESIGN.md` (sections Layout, Components, Typography, Colors).

This plan is written for an implementer who has not seen the code before. Follow it step by step. When something here does not match the code, stop and report instead of guessing.

## Rules for every step

1. Do one step at a time, in the order below. Each step is one commit. The commit message is the step's title line, for example `RD5a: library card chips and menu anchor`. Do not add Co-Authored-By or "Generated with" lines. Do not push.
2. Read `AGENTS.md` first. Its hard rules win over this plan: `minSdk 24`, no new dependencies, no bundle-format change, no em dashes (the long dash) and no arrow characters in code, comments, docs or UI text.
3. Change the look, not the plumbing. Do not change `PlaybackController`, `PlaybackService`, `ReaderViewModel`, `UnrenderedReaderViewModel`, `RenderPanelViewModel` or any `*Monitor` object unless the step says so. Keep every existing comment that explains behavior when you move code.
4. Before each commit, run these in `player/` (Windows, `gradlew.bat`). All must end in `BUILD SUCCESSFUL`:
   - `gradlew.bat :app:testCoreDebugUnitTest :app:testFullDebugUnitTest --no-daemon`
   - `gradlew.bat :app:lintCoreDebug :app:lintFullDebug`
   - `gradlew.bat :app:assembleCoreDebug`
   If a test you did not touch fails, stop and report the failure. Do not delete or weaken it.
5. Stop and report (do not improvise) when: a file or function named here does not exist, a step needs a new library, a step would change JSON the app reads from a book, or the build fails twice after your fixes.
6. New pure logic (anything with a branch or arithmetic) gets a unit test under `player/app/src/test/java/app/auloud/player/` in the same package. Compose UI gets a `@Preview` in light and dark, following `ui/AuloudComponents.kt`.
7. Icons: vendor Material Symbols Outlined (weight 400, grade 0, optical size 24, Apache-2.0) as vector drawables in `player/app/src/main/res/drawable/`, written like the existing `ic_*.xml` files. Add each new glyph to the icon row count in `docs/08-Licenses.md`.
8. UI text is plain English: "book", "make audio", "voices". Never "bundle", "render", "sid", "spool" or work-package codes (RA4, RD5 and so on) in text the user sees.
9. You cannot test on the tablet. In your report, list what needs a device check. The owner or a separate test agent does that.

Paths below are relative to `player/app/src/main/java/app/auloud/player/` unless they start with `docs/`, `player/` or `DESIGN.md`.


## Checking screens on the tablet without screenshots

`tools/ui-check/ui_check.py` reads the current screen as text (`adb exec-out uiautomator dump /dev/tty`, nothing is written on the device). Run from the repo root:
- `uv run --no-project python tools/ui-check/ui_check.py` lists every label, button, its position and size in dp, and flags buttons under 48 dp or without a label.
- `uv run --no-project python tools/ui-check/ui_check.py library` also checks the screen against its entry in `tools/ui-check/screens.json` (words that must or must not appear). Exit code 1 means a check failed; 2 means the app is not on screen (for example the tablet is locked).

Test agents use this first and take a screenshot (`adb exec-out screencap -p`) only for things it cannot see: colors, fonts, clipped or overlapping text, images and layout looks. Implementers: when a step changes a screen's words, update that screen's entry in `screens.json` (or add one) in the same commit.

---

## RD5: Book screen, listen first

What the user gets: opening a rendered book shows a player first (cover, chapter, a chapter rail, time left, big play button, 30 s skips, speed, sleep, voices). A "Read along" switch shows the text next to the player on a wide screen, or under it on a narrow one. Books without full audio get the same look on their landing page, with "Make audiobook" moved into a sheet.

What stays the same: who owns the `PlaybackController`, how books load, the render hub routing (`openChapter`, `listenAt`, `readAt` in `reader/PartialBookScreen.kt`), the chapter list screen, the battery prompt, the keep-screen-on rule.

### RD5a: library card chips and menu anchor

Two small fixes from the 2026-12-03 tablet run. File: `library/LibraryScreen.kt`.

1. **On air replaces the status chip.** Around line 242 the card shows `OnAirChip()` and then the `StatusChip`. When both show they wrap onto two lines and the card grows taller than its neighbours. Change it so that when `onAir` is true only `OnAirChip()` shows; otherwise the `StatusChip` shows as now. This applies to both the grid card and the list row (they share this code; check both call sites).
2. **Menu opens over its own cover.** The grid card's overflow button sits on the cover's top-right corner, and its `DropdownMenu` (around line 345) opens to the right, over the next book's cover. Fix: in the grid card, anchor the `DropdownMenu` to a `Box` that covers the whole cover (`Modifier.matchParentSize()` inside the cover's `Box`, aligned `TopStart`), not to the small button, so the menu opens from the cover's left edge. The button itself stays where it is. List rows are unchanged.

Tests: none new (no new logic). Existing tests stay green.
Device check: a playing book's card is the same height as the others; the Delete menu covers only its own cover.

### RD5b: player building blocks (no wiring yet)

Create new composables. Nothing on screen changes in this step.

**New file `playback/ListenPane.kt`** with:

1. `fun bookTimeLeftMs(durationsMs: List<Long>, chapterIndex: Int, positionMs: Long): Long`
   - Sum of the current chapter's remaining time (`durationsMs[chapterIndex] - positionMs`, never below 0) plus the durations of all later chapters.
   - Out-of-range `chapterIndex` or an empty list returns 0.
   - Media time, not divided by playback speed.
2. `fun formatTimeLeft(ms: Long): String`
   - At least one hour: `"3 h 12 min left"` (minutes rounded down; `"3 h left"` when minutes are 0).
   - Under one hour and at least one minute: `"12 min left"`.
   - Under one minute: `"Less than a minute left"`.
3. `enum class RailStyle { Segments, Continuous }` and `fun railStyleFor(chapterCount: Int): RailStyle`: `Continuous` when `chapterCount > 150`, else `Segments`.
4. `@Composable fun ChapterRail(durationsMs: List<Long>, chapterIndex: Int, positionMs: Long, modifier: Modifier = Modifier)`
   - One `Canvas`, 8 dp tall, full width. Draws nothing for an empty list.
   - `Segments`: one rectangle per chapter, width proportional to its duration (a chapter with duration 0 gets the same width as the smallest non-zero chapter), 2 dp gaps. Colors: chapters before `chapterIndex` use `colorScheme.secondary`, the current one `colorScheme.primary`, the rest `colorScheme.surfaceVariant`.
   - `Continuous`: one `surfaceVariant` bar, the heard part (time before the current position across the whole book) in `secondary`, and a 2 dp wide `primary` marker at the current position.
   - Content description for accessibility: `"Chapter ${chapterIndex + 1} of ${count}"` via `Modifier.semantics { contentDescription = ... }`.
5. `@Composable fun TransportRow(isPlaying: Boolean, enabled: Boolean, canPrevious: Boolean, canNext: Boolean, onPrevious, onBack30, onPlayPause, onForward30, onNext)`
   - Left to right: previous chapter, back 30 s, play/pause, forward 30 s, next chapter.
   - Play/pause: an 80 dp round `FilledIconButton` in `primary`, icon `ic_play_arrow` or `ic_pause` (swap the icon only, no animation). Content description "Play" or "Pause".
   - The other four: 48 dp `IconButton`s, at least 8 dp apart, icons `ic_skip_previous`, `ic_replay_30`, `ic_forward_30`, `ic_skip_next`. Content descriptions "Previous chapter", "Back 30 seconds", "Forward 30 seconds", "Next chapter".
   - Vendor `ic_replay_30` and `ic_forward_30` (Material Symbols names `replay_30` and `forward_30`).
6. `@Composable fun PlaybackChips(speed: Float, onSpeed, sleepRemainingMs: Long?, onSleep, onOpenVoices: (() -> Unit)?)`
   - A `FlowRow` of outlined `FilterChip`s, 8 dp apart: speed, sleep timer, and "Voices" only when `onOpenVoices != null`.
   - Reuse the label logic from `SpeedButton` and `SleepTimerButton` in `playback/PlaybackButtons.kt` (read those functions; move their label code into small functions both can call rather than copying it). Keep `SpeedButton` and `SleepTimerButton` working until RD5c removes their last callers.
7. `@Composable fun ListenPane(...)`: the whole player column, built from the pieces above. Parameters: `book: BookUiModel`, `state: PlaybackState`, `durationsMs: List<Long>`, `compact: Boolean`, `speed`, `sleepRemainingMs`, and the callbacks for transport, chips and `onDismissNotice`.
   - Full (`compact = false`), top to bottom: cover (reuse `PlayerCover` from `playback/PlayerScreen.kt`; make it `internal` if it is `private`), book title and author, chapter title, `OnAirChip()` only while `state.isPlaying`, `TransientNotice` (same as `PlayerContent` uses now), `ChapterRail`, a row with the position text on the left and `formatTimeLeft(bookTimeLeftMs(...))` on the right, `TransportRow`, `PlaybackChips`. 24 dp padding, 16 dp between groups.
   - Compact (`compact = true`, used above the reader on narrow screens): no cover and no author; chapter title, `ChapterRail`, time row, `TransportRow` with a 56 dp play button instead of 80 dp, `PlaybackChips`. 16 dp padding.
   - Keep the existing seek bar out. The rail plus 30 s skips replace it.
   - When `!state.isConnected` show "Connecting..." in `bodySmall` under the transport (use three ASCII dots or the existing string, whichever `PlayerContent` uses).

**New file `reader/BookLayout.kt`** with:

1. `enum class BookPaneLayout { PlayerOnly, SideBySide, Stacked }` and `fun bookPaneLayoutFor(widthDp: Int, readAlong: Boolean): BookPaneLayout`: `PlayerOnly` when `!readAlong`; `SideBySide` when `widthDp >= 840`; else `Stacked`. Use the width of the content area (from `BoxWithConstraints`), not the screen, so the navigation rail is already subtracted.
2. `@Composable fun BookLayout(readAlong: Boolean, player: @Composable (compact: Boolean) -> Unit, reader: @Composable () -> Unit, modifier: Modifier = Modifier)`
   - `PlayerOnly`: the player (`compact = false`) centered horizontally, at most 480 dp wide, vertically scrollable.
   - `SideBySide`: a `Row`: player (`compact = false`) 400 dp wide and vertically scrollable, a 1 dp `surfaceVariant` divider, reader with `weight(1f)`.
   - `Stacked`: a `Column`: player (`compact = true`), a 1 dp divider, reader with `weight(1f)`.
   - `reader` is only composed when `readAlong` is true (so no chapter text is loaded while the reader is hidden).

Tests (new `ListenPaneTest.kt` and `BookLayoutTest.kt`):
- `bookTimeLeftMs`: middle chapter, last chapter, position past duration (clamps to 0 for that chapter), empty list, index out of range.
- `formatTimeLeft`: 0, 59 999 ms, 60 000 ms, 3 600 000 ms, 3 h 12 min.
- `railStyleFor`: 150 and 151.
- `bookPaneLayoutFor`: `readAlong = false` at any width, 839 and 840 with `readAlong = true`.
Previews: `ListenPane` full and compact, light and dark, with a fake `PlaybackState`.

### RD5c: rendered books use the new layout

Applies to books that are fully rendered (`BookScreen` falls through to `PlayerScreen` or `ReaderSession`). File: `reader/BookScreen.kt`, `playback/PlayerScreen.kt`.

**Reading mode becomes one "Read along" switch.** Today a `ModeSwitcherRow` offers Listen, Read and Read + listen (`ReaderMode`).
- Show a "Read along" `Switch` (with its label, 48 dp row) instead of `ModeSwitcherRow` and `ModeBar`. Put it in the player pane, under the chips.
- Switch off means `ReaderMode.Listen`; switch on means `ReaderMode.ReadListen`. Save through the existing `changeMode` in `BookScreen`.
- A saved `ReaderMode.Read` (from before this change) opens as `ReadListen`. Do this mapping where `mode` is first read in `BookScreen` (`modeStore.mode()`), not in the store, and do not pause or play because of it.
- Do not delete `ReaderMode.Read`, `shouldPauseForMode` or their tests. They stay for now; the UI just no longer offers Read.
- Add a `docs/DECISIONS.md` entry (next free D-number, same format as the others): "Book screen: Read along switch replaces the three reading modes; silent reading is Read along plus pause."

**One screen, one controller.** Make `ReaderSession` the single host for rendered books in both switch positions:
1. In `BookScreen`, call `ReaderSession` for both `Listen` and `ReadListen`. Stop calling `PlayerScreen` from `BookScreen`.
2. In `ReaderSession`, the `ReaderViewModel` and the text-path load must only be created while `mode == ReadListen`. Today they are created with `remember(book.id)`; change the key to include the mode, or move them into the part that only composes when Read along is on, and make sure `viewModel.clear()` still runs when that part leaves composition (follow how it is cleared today).
3. The `PlaybackController` stays `remember(book.id)` in `ReaderSession` so flipping the switch does not reconnect or stop audio.
4. Lay the screen out as: `AuloudTopAppBar(title = book.title, onBack = onBack, actions = { Chapters action with ic_format_list_bulleted })`, then `BookLayout(readAlong = mode == ReadListen, player = { compact -> ListenPane(...) + the switch }, reader = { the existing ReaderScreen call })`.
5. Wire `ListenPane` callbacks to the same controller calls the old `ModeBar` and `PlayerContent` used: play/pause with the battery prompt check, `controller.previousChapter`, `controller.nextChapter`, speed, sleep. Back 30 s and forward 30 s call `controller.seekTo((state.positionMs -/+ 30_000).coerceIn(0, state.durationMs))`. If `durationMs` is 0 or unknown, clamp only at 0.
6. `durationsMs` comes from `chapters?.map { it.durationMs } ?: emptyList()` (`ChapterEntry.durationMs`, already loaded by `BookScreen`).
7. Keep the keep-screen-on effect, the debug memory line and the battery dialog as they are.
8. The chapter list overlay (`showChapters`) keeps working exactly as now.

**`PlayerScreen` is still used by the render hub** (`PartialBookScreen` `listenAt` path). Replace the body of `PlayerContent` (everything inside its `Column`) with `AuloudTopAppBar` plus `ListenPane(compact = false)` in a scrollable column, so rendered chapters of partial books get the same look. Keep `DebugOverlay` under `BuildConfig.DEBUG`. There is no Read along switch on this path (the hub has its own Read button).

Delete `ModeSwitcherRow`, `ModeButton` and `ModeBar` only if nothing else calls them after this step (grep the whole `player/` folder, including tests). Same for `SpeedButton`, `SleepTimerButton` and `PlayerSeekBar`.

Tests: `RenderHubRoutingTest` and `ReaderModesTest` stay green. Add a unit test for the `Read` to `ReadListen` mapping if you wrote it as a function (recommended: `fun shownMode(saved: ReaderMode): ReaderMode` in `reader/ReaderModes.kt`).
Device check: switch on and off while playing (audio must not stop); landscape shows player left and text right; portrait shows compact player above the text; screen-off playback still continues with the switch off.

### RD5d: unrendered and partial books, listen-first landing

Applies to books that open the render hub (`reader/PartialBookScreen.kt`, the branch that shows `RenderPanel`, around line 420). Routing stays exactly as is.

Replace the landing page column with:
1. `AuloudTopAppBar(title, onBack, actions = { Chapters action })` (keep the existing title).
2. A centered column, max 480 dp wide: cover (`PlayerCover`), title, author.
3. A primary `Button` 56 dp tall, full column width: label "Listen now" when `listenLive` is true, otherwise "Listen". Same `onClick` and `enabled` as the current Listen button.
4. An `OutlinedButton` "Read" with the current Read `onClick`.
5. A row of two `OutlinedButton`s: "Make audiobook" (opens the sheet below) and "Voices" (current `showBookVoices = true`).
6. The existing debug section under `isRenderDebugAvailable(BuildConfig.DEBUG)` stays at the bottom.

**"Make audiobook" sheet.** A Material 3 `ModalBottomSheet` (12 dp top corners per DESIGN.md) holding the existing `RenderPanel(...)` call with exactly the same arguments, inside a vertically scrollable column. A `var showMakeAudio by remember(book.id) { mutableStateOf(false) }` opens it. Back closes the sheet first (the sheet handles this; check it on the build). `panelVm.ensureWordCounts()` must still run when the panel is visible: move the `LaunchedEffect(map) { panelVm.ensureWordCounts() }` inside the sheet content.
- While a render is running, show a one-line status under the buttons on the landing page so the user sees progress without opening the sheet. Use the progress text the panel state already has (read `render/RenderPanel.kt` to find it). If there is no ready-made text, show "Making audio..." while a job is running and nothing otherwise. Do not add new fields to `RenderPanelViewModel`.

Not in this step: the live-voice transport inside the reader (`LiveListenBar` in `reader/UnrenderedBookScreen.kt` and the hub's reader path) keeps its current controls. Restyling it with `ListenPane` needs sentence-based skips and is a follow-up (add a line to `docs/plans/V4-FollowUps.md`: "Live voice transport: reuse ListenPane with previous and next sentence instead of 30 s skips").

Tests: `RenderHubRoutingTest` stays green. No new logic expected.
Device check: a fresh EPUB import opens to the landing page; Listen now starts live voice; Make audiobook sheet opens, starts and cancels a render; Back closes the sheet, then leaves the book.

### RD5e: docs

- Tick nothing in the roadmap that needs the device.
- In `docs/plans/V4-Redesign.md`, mark RD5 as done with the commit hashes.
- Update `docs/06-PlayerDesign.md` section 6 (Screens) in a few lines: book screen is listen-first, Read along switch, Make audiobook sheet.

---

## RD6: Reader

What the user gets: book text in Source Serif 4 with comfortable spacing, a highlight that reads well in light, dark and sepia, a text-options sheet (size, spacing, sepia, speaker names), a small "Play from here?" bar instead of a dialog, smoother following, and speaker names next to dialogue in multi-voice books.

Main file: `reader/ReaderScreen.kt`. Both reader view models feed the same `ReaderScreen`, so changes there reach rendered, partial and unrendered books.

### RD6a: reading surface and sepia

1. **Colors.** In `ui/theme/Color.kt`, add a reader palette: `data class ReaderColors(val background: Color, val onSurface: Color, val onSurfaceVariant: Color, val highlight: Color, val cue: Color)` and `fun readerColors(dark: Boolean, sepia: Boolean): ReaderColors`. Light and dark take their values from the app scheme plus `auloudExtraColors(dark)`; sepia uses the `sepia-*` values from the `DESIGN.md` front matter (`#F1E4CC`, `#3B2E22`, `#6A5642`, `#E3C48C`, `#86301E`). Sepia wins over dark when both are set.
2. **Store.** In `settings/ReaderModeStore.kt` add `readerSepia(): Boolean` / `setReaderSepia` (default false), `lineSpacing(): ReaderLineSpacing` / `setLineSpacing` (default `Normal`), and `speakerNames(): Boolean` / `setSpeakerNames` (default true, owner decision in DESIGN.md). Implement them in `settings/PrefsReaderModeStore.kt` the same way the existing keys are done, and in every fake store the tests use (grep for `: ReaderModeStore`).
3. **Line spacing.** New `enum class ReaderLineSpacing(val multiplier: Float) { Compact(1.4f), Normal(1.6f), Relaxed(1.8f) }` next to `ReaderFontSize`.
4. **Font sizes.** Change `ReaderFontSize.bodySp` (bottom of `ReaderScreen.kt`) to Small 14, Medium 18, Large 22, ExtraLarge 28 (DESIGN.md: default 18, range 14 to 28). Check `HeadingBlock` still scales sensibly (headings 1.3 times body is fine).
5. **Text style.** `ParagraphBlock` uses `ReaderTextStyle` (`ui/theme/Type.kt`) with `fontSize = size.sp` and `lineHeight = (size * spacing.multiplier).sp`, color `ReaderColors.onSurface`.
6. **Measure and margins.** The text column is at most 34 em wide (compute `(34 * fontSizeSp).dp` as the max width; it is close enough), centered, with 24 dp side padding; 6 dp between paragraphs (DESIGN.md Layout).
7. **Background.** The reader's `LazyColumn` sits on `ReaderColors.background`. Only the reader area turns sepia; the app bar and player pane keep the app theme.
8. **Highlight.** The highlight path color becomes `ReaderColors.highlight`. Keep drawing it in `drawWithCache`/`onDrawBehind` as now. DESIGN.md asks for 4 dp corners and 4 x 8 dp padding. A `Path` cannot be padded directly, so draw one rounded rectangle per line instead: for each line the range covers, take `getLineLeft/Right/Top/Bottom` clipped to the range's start and end offsets (`getHorizontalPosition`), inflate by 8 dp horizontally and 4 dp vertically, and `drawRoundRect` with 4 dp corners. Build the list of rects inside `drawWithCache` so it is only rebuilt when the range or layout changes. If this gets complicated, keep `getPathForRange` and only change the color, and say so in your report.
9. Pass the new values (`lineSpacing`, `sepia`) into `ReaderScreen` as parameters with defaults, the same way `fontSize` and `dialogueMarking` are passed now. Read them where `fontSize` is read today (`reader/BookScreen.kt` `ReaderSession`, and the hub and unrendered reader call sites; grep `ReaderScreen(`).

Tests: `readerColors` returns the sepia values when `sepia = true` in both light and dark; the new store keys round-trip in the fake store; `ReaderLineSpacing` multipliers. Contrast for sepia is already measured in DESIGN.md.
Device check: screenshots of the reader in light, dark and sepia, at font scale 1.0 and 1.3.

### RD6b: text-options sheet

1. New file `reader/TextOptionsSheet.kt`: a `ModalBottomSheet` titled "Text options" with:
   - Text size: a single-choice segmented button row (`SingleChoiceSegmentedButtonRow`), labels "Small", "Medium", "Large", "Extra large".
   - Line spacing: segmented row "Compact", "Normal", "Relaxed".
   - Sepia page: a `Switch` row.
   - Speaker names: a `Switch` row with supporting text "Show who is speaking next to dialogue".
   - Dialogue color: a `Switch` row for the existing `dialogueMarking` setting.
2. Every change saves to `ReaderModeStore` at once and applies at once. Today `fontSize` and `dialogueMarking` are read once with `remember(book.id) { modeStore.fontSize() }`. Turn each into `var x by remember(book.id) { mutableStateOf(modeStore.x()) }` and update both the state and the store on change.
3. Open the sheet from a "Text options" app bar action on the book screen, shown only while the reader is visible (Read along on, or the hub and unrendered readers). Icon: vendor `ic_format_size` (Material Symbols `format_size`). For the hub and unrendered readers, add the action through `ReaderScreen`'s existing top-bar code (read `ReaderMenu` in `ReaderScreen.kt`) rather than a second app bar.
4. Leave the existing reader settings in `settings/SettingsScreen.kt` alone. RD8 regroups Settings.

Tests: none new beyond RD6a unless you add logic.
Device check: each option changes the text at once and survives leaving and reopening the book.

### RD6c: "Play from here?" bar

In `ReaderScreen.kt` around line 234, the tap-to-jump confirm is an `AlertDialog` ("Jump to this line?"). Replace it with a bar at the bottom of the reader:
- A `Surface` with `colorScheme.inverseSurface` / `inverseOnSurface`, 8 dp corners, 16 dp margin, aligned to the bottom of the reader `Box`. Text "Play from here?", then `TextButton`s "Jump" and "Cancel" (`inversePrimary` text color). Same `onConfirmTapJump` and `onDismissTapJump` callbacks.
- System Back while the bar shows calls `onDismissTapJump` (`BackHandler(enabled = <bar is showing>)`).
- Keep the "Back to now" button working; if both show, stack the bar above "Back to now" so neither covers the other.
- No auto-dismiss timer.

Tests: existing `ReaderTapTest` stays green.
Device check: tap a sentence, the bar appears at the bottom, Jump plays from there, Cancel and Back dismiss it.

### RD6d: following smoothness

Background: `logs/device-test-feedback-2026-11-30.md` (search "jank"). Earlier fixes moved the highlight to a draw layer. Two suspects remain.

1. **Per-recomposition lambda.** In `ParagraphBlock`, `onTextLayout = { hitLayout[0] = it; onTextLayout(block.id, it) }` creates a new lambda on every recomposition. Wrap it: `val layoutCallback = remember(block.id, onTextLayout) { { r: TextLayoutResult -> hitLayout[0] = r; onTextLayout(block.id, r) } }` and pass `layoutCallback`.
2. **Scroll restarts.** In the follow `LaunchedEffect` (around line 395), `animateScrollToItem` is cancelled and restarted when the target changes. When the new target block is already visible and the sentence line is inside the middle third of the viewport, skip the scroll. Check whether `autoScrollTarget` already returns null in that case (read it in `reader/ReaderFollow.kt`). If it does, change nothing here and say so in the report. If it does not, add that rule to `autoScrollTarget` (pure function) with a unit test in `ReaderFollowTest.kt`.
3. **Measure** (for the test agent, not the implementer). On the tablet, with a rendered book in Read along, playing at 1.0x:
   - `adb shell dumpsys gfxinfo app.auloud.player reset`, play 60 s, then `adb shell dumpsys gfxinfo app.auloud.player`. Record "Janky frames" and the 90th percentile.
   - Do this once on the build before RD6d and once after. Write both numbers into the RD6d section of `docs/plans/V4-Redesign.md`.

### RD6e: speaker cues (multi-voice books)

DESIGN.md signature move. Only books whose sentences carry real speaker names show cues: 1.x books rendered by Scribe with a cast (`speaker` such as `"Ana"`). 2.0 books only have `narrator` and `dialogue` (no names), so they show no cues and the column collapses.

1. Pure functions in new `reader/SpeakerCues.kt`:
   - `fun cueName(speaker: String): String?`: null for `narrator` and `dialogue` (use `isDialogueSpeaker` from `reader/DialogueMarking.kt` plus a narrator check), otherwise `speaker.uppercase()`.
   - `fun blockCue(block: Block): String?`: the `cueName` of the first sentence in the block that has one, else null.
   - `fun chapterHasCues(blocks: List<Block>): Boolean`.
2. Layout in `ParagraphBlock` (only when the speaker-names setting is on and `chapterHasCues` is true for the chapter):
   - Width 600 dp and up: a `Row` with a 112 dp cue column on the left (`CueTextStyle`, `ReaderColors.onSurfaceVariant`, top aligned with the paragraph's first line) and the paragraph on the right. Blocks without a cue keep the empty 112 dp column so text lines up.
   - Under 600 dp: the cue sits on its own line above the paragraph, left aligned.
   - The cue turns `ReaderColors.cue` while the highlighted sentence is in that block. Read the highlight with a `derivedStateOf` like `highlightRange` so only that block recomposes.
3. When the setting is off or the chapter has no cues, the layout is exactly what RD6a produced.

Tests: `SpeakerCuesTest`: narrator and dialogue give null, `"Ana"` gives `"ANA"`, a block with narration then Ana gives `"ANA"`, a chapter of only narrator and dialogue has no cues. Use small hand-built `Block`/`Sentence` objects (`bundle/ChapterText.kt`).
Device check: a multi-voice test book shows names beside dialogue on the tablet and above it on a phone-width window; a 2.0 book shows no column.

### RD6f: docs

- Mark RD6 done in `docs/plans/V4-Redesign.md` with commit hashes and the RD6d frame numbers.
- `docs/06-PlayerDesign.md` section 6: reader text options, sepia, speaker cues, Play from here bar.

---

## Out of scope for RD5 and RD6

- Sentence skip buttons (DESIGN.md "Skip") and the live-voice transport restyle: follow-up, see RD5d.
- Settings regrouping and the leftover developer wording: RD8.
- Any change to how audio is made, loaded or saved.
