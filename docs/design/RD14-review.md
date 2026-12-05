# RD14 design review (Player)

Method: the impeccable skill is not run here, so the critique and audit were done by hand against DESIGN.md, using the RD14a screenshots (Tab A7, portrait, font scale 1.3, light and dark). Screens: library, library with Now playing, book screen (read along off and on), reader in sepia, landing, Make audiobook sheet, chapters, settings, voices, receive.

## Fixed (commit "RD14b: design review fixes")

- Generated cover at thumbnail size (Now playing bar 40 dp, compact list 56 dp) drew clipped title text ("..." and "A..."). Now covers narrower than 72 dp draw the colored block with the title's first letter only. File: player/app/src/main/java/app/auloud/player/library/LibraryScreen.kt.
- Book screen and partial-book screen showed a gray stock book icon when a book has no cover. DESIGN.md says a book without a cover gets the generated cover, never a stock image. `PlayerCover` now takes the book and draws the generated cover. Files: playback/PlayerScreen.kt, playback/ListenPane.kt, reader/PartialBookScreen.kt.

## Per screen

- Library: matches. Flat cards, 4 dp covers with hairline, status chips with words, On air chip only on the playing book, FAB with Add book, one FAB. Thumbnail fix above.
- Library with Now playing bar: On air chip present only while playing, matches. Cover thumbnail fixed.
- Book screen, read along off and on: matches (serif title, rail with heard, current and rest colors, 80 dp play button, three outlined chips, toggle). Gray placeholder cover fixed. On air chip only shows while playing (paused in the set, so absent: correct).
- Reader, sepia: reader surface uses sepia colors. The top bar stays cream. DESIGN.md says sepia applies to the reader surface only and the chrome around it stays light, so this is correct and was not changed.
- Landing: matches on copy and hierarchy. Debug text block under the buttons is debug-only.
- Make audiobook sheet: plain words, 12 dp top corners, one primary action. See taste calls for copy.
- Chapters: words are plain ("No audio yet", "Make audio"). See taste calls for layout.
- Settings: sections, 72 dp rows with supporting text, switches, plain words. Matches.
- Voices: engine radios, cards per role, 48 dp-style controls, plain role words. Developer block is debug-only.
- Receive: plain words, flat. No rail on this screen by design.
- Dark theme: same structure, colors come from the dark roles, contrast looks right. No separate deviations found.

## Taste calls for the owner (not changed)

1. Buttons are Material pills (fully round). DESIGN.md says buttons are 8 dp radius (play button and chips excepted). Changing it means restyling every Button, so left for a decision.
2. Chapter list rows are stacked (title, time, status, button) instead of DESIGN.md's fixed columns (number, title, length, status) with a status chip and a "Heard" mark. A layout change, not a one-line fix.
3. Dialogue color in the reader uses the tertiary role (olive green). DESIGN.md does not list a dialogue color. Keep it, or switch to a role from the palette.
4. Voices screen shows raw engine names ("beep", "system (recommended)", "system") and voice codes (IOM, IOL). Plain-language call.
5. Make audiobook sheet copy: "366 chapter(s)", "12504.1 MB" and "Narrator English (United States) IOM at 1.00x" read technical.
6. Chapters screen has a stray "Now playing" label at the right edge of one row, unlabeled otherwise; consider a chip.
7. The Make audiobook sheet buttons (Whole book, Next N, From here) look like three unrelated buttons; a segmented choice would read better.
8. Receive screen content sits at a smaller side margin than other screens (about 12 dp versus 16 dp).
