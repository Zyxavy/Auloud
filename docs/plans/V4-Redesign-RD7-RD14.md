# V4 Redesign: RD7 to RD14 implementation plan

Status: written 2026-12-03, not started. Parent plan: `docs/plans/V4-Redesign.md`. Earlier steps: `docs/plans/V4-Redesign-RD5-RD6.md` (do RD5 and RD6 first). Design source: `DESIGN.md`.

RD12 and RD13 (egui Scribe) are superseded by `docs/plans/V4-TauriShell.md` and are not in this plan. RD14 here covers the Player only.

This plan is written for an implementer who has not seen the code before. Follow it step by step. When something here does not match the code, stop and report instead of guessing.

## Rules for every step

Same rules as `docs/plans/V4-Redesign-RD5-RD6.md` "Rules for every step". The short version:

1. One step at a time, in order, one commit each, message = the step's title line (for example `RD7a: import result summary first`). No Co-Authored-By or "Generated with" lines. No push.
2. `AGENTS.md` wins: `minSdk 24`, no new dependencies, no bundle-format change, no em dashes and no arrow characters anywhere you write.
3. Change the look and the words, not the plumbing. Do not change view models, services, stores or monitors unless the step says so. Keep comments that explain behavior.
4. Before each commit, in `player/`: `gradlew.bat :app:testCoreDebugUnitTest :app:testFullDebugUnitTest --no-daemon`, `gradlew.bat :app:lintCoreDebug :app:lintFullDebug`, `gradlew.bat :app:assembleCoreDebug`. All `BUILD SUCCESSFUL`. A failing test you did not touch: stop and report.
5. Stop and report when a named file or function does not exist, a step needs a library, or the build fails twice after your fixes.
6. New logic with a branch or arithmetic gets a unit test. New composables get light and dark `@Preview`s.
7. Icons: Material Symbols Outlined vector drawables in `player/app/src/main/res/drawable/`, like the existing `ic_*.xml`; update the glyph count in `docs/08-Licenses.md`.
8. UI words: "book", "make audio", "voices". Never "bundle", "render", "sid", "spool", "manifest", "SAF" or work-package codes in text the user sees. Debug-only screens may keep technical words.
9. Reuse the shared blocks in `ui/AuloudComponents.kt`: `AuloudTopAppBar`, `AppBarAction`, `SectionHeader`, `AuloudListRow`, `EmptyState`, `StatusChip`, `OnAirChip`, `AuloudIcon`. Read that file before you start.
10. You cannot test on the tablet. List what needs a device check in your report.

Paths are relative to `player/app/src/main/java/app/auloud/player/` unless they start with `docs/`, `player/` or `DESIGN.md`.


## Checking screens on the tablet without screenshots

`tools/ui-check/ui_check.py` reads the current screen as text (`adb exec-out uiautomator dump /dev/tty`, nothing is written on the device). Run from the repo root:
- `uv run --no-project python tools/ui-check/ui_check.py` lists every label, button, its position and size in dp, and flags buttons under 48 dp or without a label.
- `uv run --no-project python tools/ui-check/ui_check.py library` also checks the screen against its entry in `tools/ui-check/screens.json` (words that must or must not appear). Exit code 1 means a check failed; 2 means the app is not on screen (for example the tablet is locked).

Test agents use this first and take a screenshot (`adb exec-out screencap -p`) only for things it cannot see: colors, fonts, clipped or overlapping text, images and layout looks. Implementers: when a step changes a screen's words, update that screen's entry in `screens.json` (or add one) in the same commit.

---

## RD7: Import flow

File: `library/ImportScreen.kt`. State types: `ImportUiState` in `library/ImportViewModel.kt` (do not change them).

### RD7a: import result summary first

Rewrite `SucceededContent`:
1. `AuloudTopAppBar(title = "Book added")` with no back arrow (the Done button and system Back already dismiss).
2. A centered column, max 560 dp wide, 24 dp padding:
   - The book title (`report.title`) in `headlineSmall`, the author (`report.author`, hide when null) in `bodyLarge` `onSurfaceVariant`.
   - One line: `"${report.chapters} chapters, ${formatWordCount(report.words)} words"`. Add `fun formatWordCount(words: Int): String` in the same file: thousands with a comma separator, using `java.text.NumberFormat.getIntegerInstance(Locale.US)` (works on API 24).
   - A primary `Button` "Done", full column width, 56 dp tall, calling `onDismiss`.
3. Under Done, two collapsed sections, each only when its list is not empty:
   - "Removed while cleaning (N)" for `report.drops`.
   - "Notes (N)" for `report.warnings`.
   - Each is a row (`AuloudListRow` or a clickable `Row`, 48 dp minimum) with an expand icon (`ic_expand_more` / `ic_expand_less`, vendor both). Tapping toggles a `var open by remember { mutableStateOf(false) }`. When open, show `CappedList` as now (keep the cap; it prevents a 10 s freeze).
4. Keep the comment about Done sitting above the lists.

Tests: `formatWordCount(0)`, `(999)`, `(1234)`, `(1234567)`.

### RD7b: progress, already in library, failed, cancelled

1. `CopyingContent` and `ImportingContent`: `AuloudTopAppBar(title = "Adding book")` with no back arrow. Under it, a centered column (max 560 dp): the book name in `titleMedium`; the progress bar; the existing progress text; `ImportSilenceLine` (keep its logic, change its text to `"No progress for ${secs} s. Still working on: $last"`); an `OutlinedButton` "Cancel".
2. `AlreadyInLibraryContent`: use `EmptyState` with headline "Already in your library", body "This book was added before, so nothing changed.", action "Done".
3. `FailedContent`: headline "Could not add this book" in `colorScheme.error`, then `state.headline`, then the details inside a collapsed "Details (N)" section like RD7a (closed by default), then a `Button` "Close".
4. `CancelledContent`: `EmptyState` with headline "Adding cancelled", body "Nothing was added to your library.", action "Close".
5. Check the `ImportPhase.label()` words are plain ("Reading book structure", "Preparing", "Saving", "Checking" are fine; leave them).

Tests: none new. Device check: import an EPUB, cancel one import, import the same EPUB twice, import a broken file.

---

## RD8: Settings regrouped

File: `settings/SettingsScreen.kt` (716 lines). Read the whole file first. Today it is one column of sections, each with a title and `Button`s: Book folders, Appearance, Reading, Model packs, Licenses, Battery optimization, Voices, and a debug-only Reader preview.

### RD8a: new section order and list rows

1. Order the screen into these sections, each started with `SectionHeader`:
   - **Playback**: "Default speed" (shows the saved speed from `ReaderModeStore.playbackSpeed()`; tapping cycles with the same `nextSpeed` the player uses), "Keep playing with the screen off" (opens the existing battery dialog; supporting text "Stops the tablet from pausing Auloud to save battery").
   - **Reading**: Appearance (theme), font size, keep screen on, mark dialogue. Move the existing controls here. Change "Applies in Read and Read + listen." to "Applies while the text is showing." (RD5 removed those mode names).
   - **Voices**: the existing "Choose voices" entry, the voice-app links (Google voices, Android voice settings), and Model packs (full flavor; keep whatever flavor checks exist).
   - **Library and storage**: Book folders (keep the list, Add folder, Remove), plus a new row "Receive books from your computer" that navigates to the receive screen. Add an `onOpenReceive: () -> Unit` parameter to `SettingsScreen` and pass `{ navController.navigate(ROUTE_RECEIVE) { launchSingleTop = true } }` from `MainActivity`.
   - **About**: "Licenses" row, and a version row "Version ${BuildConfig.VERSION_NAME}" (move the existing version text here).
   - **Developer** (only when `BuildConfig.DEBUG`): the reader preview entry and anything else already debug-gated.
2. Turn each "title + text + Button" block into one `AuloudListRow` (leading 24 dp icon, label, supporting text, the whole row clickable, 72 dp with supporting text). Switch settings get a trailing `Switch`. Icons: reuse what exists; vendor `ic_speed`, `ic_battery`, `ic_record_voice`, `ic_folder`, `ic_wifi`, `ic_info`, `ic_code` as needed (Material Symbols `speed`, `battery_saver`, `record_voice_over`, `folder`, `wifi`, `info`, `code`).
3. Do not change what any setting does or how it is stored.

### RD8b: developer wording

From the 2026-12-03 tablet run. In the reader preview entry (around line 279):
- Title "Reader preview (RA4)" becomes "Reader preview".
- Text "Temporary look-check of the real reader. Wired to playback in RA7." becomes "Check the reader look without playing a book."
- Then grep `settings/`, `tts/`, `render/`, `library/`, `receive/`, `reader/`, `playback/` for user-visible strings (`Text(`, `text = "`, `label = `) that contain a work-package code (regex `\b(RA|RD|WP|IN|RN|ST|VS|CP|TR|CA|PDF)[0-9]+`). Replace each with plain words. Leave code comments alone.
- `settings/ReleaseGuards.kt` and its test must stay green (the preview stays debug-only).

Tests: existing settings tests stay green. Device check: every row opens what it says; Back from Licenses and Voices returns to Settings.

---

## RD9: Voices and the make-audio panel

### RD9a: voice screen

File: `tts/VoiceAuditionScreen.kt` (263 lines, composables `VoiceAuditionScreen`, `BeepSelfCheckCard`, `RoleCard`).
1. Replace the "Back" `TextButton` and "Voices" title row with `AuloudTopAppBar(title = "Voices", onBack = onBack)`.
2. Engine choice: a `SectionHeader("Speech engine")` then one `AuloudListRow` per engine with a trailing `RadioButton` (selected = current engine), instead of the Button / TextButton pair. Keep the "No speech engine is ready yet..." text, reworded to "No voices are ready yet. Android voices appear a few seconds after the app starts."
3. `RoleCard` becomes a card (`OutlinedCard`, 4 dp corners per DESIGN.md) per role with:
   - Title: "Narrator" or "Dialogue" (whatever the role title is today, but these two words for the two built-in roles).
   - Supporting text: "Reads the story" for narrator, "Reads what characters say" for dialogue.
   - The voice picker. Show a friendly label instead of the raw id. Add `fun voiceLabel(id: String, localeTag: String?): String` in a new `tts/VoiceLabels.kt`: when `localeTag` is not null, `Locale.forLanguageTag(localeTag).getDisplayName(Locale.US)` plus the last segment of the id that is not `local`/`network` (for `en-us-x-sfg-local` that is `sfg`, shown upper case: "English (United States) SFG"); otherwise the id. The raw id stays as supporting text in the menu item. If the voice object has no locale field, pass null and say so in your report.
   - Speed: keep the minus and plus buttons but as 48 dp `IconButton`s (vendor `ic_remove`, `ic_add` exists) with content descriptions "Slower" and "Faster"; the value text as now.
   - A "Play sample" `FilledTonalButton` (icon `ic_play_arrow`) and "Stop" when playing, replacing "Preview <title>".
   - Engine name in `bodySmall` `onSurfaceVariant` at the bottom of the card.
4. "Match voice levels" keeps its behavior; make it an `OutlinedButton` under the cards with supporting text "Makes narrator and dialogue equally loud".
5. `BeepSelfCheckCard` stays debug-only; move it to the bottom under `SectionHeader("Developer")`.
6. Apply the same app bar and `SectionHeader` treatment to `tts/BookVoiceScreen.kt` (per-book voices). Do not restructure that file beyond the bar, headers and wording.

Tests: `voiceLabel` with a tag and an id ending in `-local`, with a null tag, with an id that has no dashes.

### RD9b: make-audio panel words and progress

File: `render/RenderPanel.kt`, helpers in `render/RenderUiState.kt`. The panel now lives in the "Make audiobook" sheet (RD5d).
1. Title "Render audio" becomes "Make audiobook".
2. Word changes (user-facing only):
   - "Start rendering" becomes "Make audio".
   - "Rendering" in `jobProgressLine` becomes "Making audio".
   - "Delete rendered audio?" becomes "Delete this book's audio?"; its text becomes "The text stays. You can make the audio again later."
   - "Every chapter already has audio." stays.
   - `formatWallRange`: "of rendering" becomes "to make" ("about 2 h to 3 h to make"; "less than a minute to make").
   - Any remaining "render" or "unrendered" in strings the user sees: "make audio" / "without audio".
3. Progress line while running: `"Making audio: chapter ${done + 1} of ${total}"` and, on a second line, the time estimate when the panel has one. Read `computeRenderEstimate` in `render/RenderPanelViewModel.kt` (around line 622) first: if the estimate is computed for the chapters still left, show `"About ${formatShortDuration(fast)} to ${formatShortDuration(slow)} left"`. If it is for the whole plan from the start, do not show a time and say so in the report. Do not add fields to `RenderPanelState`.
4. Buttons stay: Pause and Cancel while running; Resume and Cancel when paused; Retry and Cancel when failed.
5. Update the existing tests that assert the old strings (grep `test/` for "rendering", "Render audio"). Changing an assertion to the new words is expected here; changing what a test checks is not.

Tests: a new test for the progress line text (make `jobProgressLine` `internal` if needed).
Device check: start, pause, resume and cancel from the sheet; the landing page status line from RD5d still updates.

---

## RD10: First run and empty states

### RD10a: first-run screens

1. New `settings/FirstRunStore.kt`: `interface FirstRunStore { fun isDone(): Boolean; fun markDone() }` and `PrefsFirstRunStore` on `SharedPreferences`, written like `settings/PrefsThemeStore.kt`.
2. Existing installs must not see it: in `MainActivity`, at the first composition, if `!firstRunStore.isDone()` and the library already has at least one book (`state.books.isNotEmpty()` after the first scan finishes, `!state.isScanning`), call `markDone()` and skip.
3. New `FirstRunScreen.kt` in `app.auloud.player` with three pages in one composable (a `var page by rememberSaveable { mutableIntStateOf(0) }`), each a centered column max 560 dp with one primary button at the bottom:
   - **Welcome**: app name in `displaySmall`, "Turn your books into audiobooks and listen with the screen off.", button "Get started".
   - **Your books**: "Auloud keeps books in its own folder. You can also add a folder you already use.", primary "Use Auloud's folder" (next page), secondary `OutlinedButton` "Add a folder" (calls `folderAccess.launchFolderPicker()`, then next page).
   - **Keep playing**: "Android may pause Auloud to save battery when the screen is off. Allow Auloud to keep playing?", primary "Open battery settings" (calls `BatterySettingsIntents.openBatterySettings` and marks `PrefsBatteryPromptStore` shown), secondary `TextButton` "Not now" (marks it shown). Skip this page when `BatterySettingsIntents.isExemptionGranted` is already true. Either button finishes: `firstRunStore.markDone()`.
   - System Back on page 1 or 2 goes to the previous page; on page 0 it leaves the app as usual.
4. In `MainActivity`, show `FirstRunScreen` instead of the `NavHost` (and without the navigation rail or bar) while `!firstRunStore.isDone()`. Keep `firstRunDone` in a `mutableStateOf` so finishing switches to the library at once.
5. Do not touch storage permissions here. The library's existing permission prompt still runs after first run.

Tests: `FirstRunStore` fake round-trip; a pure `fun firstRunPages(exemptionGranted: Boolean): List<FirstRunPage>` (welcome, books, battery; no battery page when granted).
Device check: a fresh install (owner does `adb uninstall` or clear data themselves) shows the three pages; an existing install with books does not.

### RD10b: empty and error states, plain words

1. Find every user-facing string with a banned word. Run from `player/app/src/main/java`:
   `rg -n --pcre2 '(Text\(|text = |label = \{ Text\().*"[^"]*\b(bundle|render|sid|spool|manifest|SAF|TTS)\b' -i`
   Fix each hit that is not inside a `BuildConfig.DEBUG` block or a debug-only composable. Suggested words: bundle = "book" or "book folder"; render / rendered = "make audio" / "has audio"; TTS = "voice"; manifest = "book file"; SAF / picked folder = "folder you added".
2. Make sure these screens show an `EmptyState` (headline, one sentence, one action) instead of a bare line or nothing:
   - Chapter list with no chapters (`reader/ChapterListScreen.kt`): "No chapters found" / "This book's chapter list could not be read." / "Back".
   - Reader chapter load failure (`reader/ReaderScreen.kt`, the failed state): "This chapter could not be opened" / "Try another chapter, or remove and add the book again." / "Chapters".
   - Voices with no engine (RD9a covers the words; check it uses `EmptyState`).
   - Model packs with none found (`settings/SettingsScreen.kt`): keep the existing instructions as the body text.
3. Do not change the error handling itself, only what is shown.

Tests: update string assertions that change. Device check: open a book whose folder was removed; open the chapter list of a broken book (use a test fixture copy).

---

## RD11: Accessibility pass

### RD11a: code checks

1. **Icon buttons.** Grep for `IconButton(`, `AppBarAction(`, `AuloudIcon(`, `Icon(`. Every icon that is the only content of a clickable has a non-null content description. Decorative icons next to a text label pass `null`. Fix the misses.
2. **Touch targets.** Every clickable is at least 48 x 48 dp. Check custom `Modifier.clickable` rows and the RD5 chips. Use `Modifier.minimumInteractiveComponentSize()` where needed.
3. **Contrast test.** Extend `player/app/src/test/java/app/auloud/player/ui/theme/AuloudThemeTest.kt` to cover every text-on-background pair in light, dark and the RD6 sepia reader colors, using the same contrast helper it already uses. AA is 4.5:1 for text. If a pair fails, stop and report the pair and ratio (the color values come from DESIGN.md and need the owner).
4. **Reading order.** On the player pane (RD5) and the reader, group things TalkBack should read together with `Modifier.semantics(mergeDescendants = true)` (cover + title + author; time row). The play button's description says "Play" or "Pause". The chapter rail has its description from RD5b.
5. **Font scale.** Add `@Preview(fontScale = 1.3f)` variants for the library card, the player pane, a settings row and the import summary. Fix any text that clips (use `maxLines` with ellipsis only where truncation is acceptable: titles, authors).

Tests: the contrast test. Report every fix as a list.

### RD11b: device checks (test agent with owner permission)

`adb shell settings put system font_scale` writes a device setting, so the owner must approve it first (`AGENTS.md` rule 8).
- Screenshots of Library, book screen (Read along off and on), reader, Settings, Voices and the import summary at font scale 1.3, then restore 1.0.
- TalkBack order on the player pane and the reader: needs the owner (the test agent cannot listen).

---

## RD14: Verification and docs (Player)

### RD14a: screenshot set

A test agent on the tablet, after RD5 to RD11 are in:
1. Install with `adb install -r`, launch only with `am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n app.auloud.player/app.auloud.player.MainActivity` (plain `am start -n` stacks copies of the app and breaks Back).
2. Theme switching: use the app's own Settings theme choice (Light, then Dark), not `cmd uimode`.
3. For each theme, screenshots (`adb exec-out screencap -p`) of: Library (with books and with the Now playing bar), book screen with Read along off and on, reader in sepia, Make audiobook sheet, chapter list, Settings, Voices, Receive, import summary. Portrait only unless the owner rotates the tablet.
4. Save to `docs/design/screens/rd14/<theme>-<screen>.png`. Note: the PNGs go in the repo only if the owner agrees; otherwise keep them in the scratchpad and list the paths.

### RD14b: design review

Run `/impeccable critique` and `/impeccable audit` against `DESIGN.md` with the RD14a screenshots. Fix only clear deviations from DESIGN.md (wrong color role, wrong size, missing state). List anything that is a taste call for the owner instead of changing it.

### RD14c: docs

- `docs/06-PlayerDesign.md` section 6 (Screens): one short paragraph per screen as it is now.
- `docs/ui-runbook.md`: how to launch, switch theme, and take the screenshot set (the launch command from RD14a).
- `docs/DECISIONS.md`: check that the world choice (On Air), `navigation-compose` (D-231) and the Read along change from RD5c are logged; add any that are missing.
- `docs/plans/V4-Redesign.md`: mark each RD done with its commit hashes; leave device-only checks unticked under "Needs device test (owner)".

---

## Out of scope

- Scribe (Tauri) styling: `docs/plans/V4-TauriShell.md`.
- New features, new engines, new settings beyond what a step names.
- Sentence skip and live-voice transport restyle (follow-up from RD5d).
