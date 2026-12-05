---
name: Auloud
description: Multi-voice audiobooks of your own books, offline, on an old tablet. Direction A, On Air.
status: "Approved by owner 2026-12-03"
colors:
  light-background: "#F7F2EA"
  light-surface: "#FFFCF7"
  light-surface-variant: "#ECE3D6"
  light-on-surface: "#221B16"
  light-on-surface-variant: "#5A4E44"
  light-outline: "#8C7E72"
  light-primary: "#8E2F1C"
  light-on-primary: "#FFFFFF"
  light-primary-container: "#FFDAD0"
  light-on-primary-container: "#3A0A02"
  light-secondary: "#6B5A33"
  light-secondary-container: "#F3E1B6"
  light-on-secondary-container: "#251A00"
  light-error: "#BA1A1A"
  light-highlight: "#F6D9A8"
  light-cue: "#8E2F1C"
  dark-background: "#16110E"
  dark-surface: "#1E1814"
  dark-surface-variant: "#3A302A"
  dark-on-surface: "#EDE0D6"
  dark-on-surface-variant: "#D4C3B6"
  dark-outline: "#9D8D81"
  dark-primary: "#FFB4A2"
  dark-on-primary: "#5C1A0B"
  dark-primary-container: "#74291A"
  dark-on-primary-container: "#FFDAD0"
  dark-secondary: "#DCC497"
  dark-secondary-container: "#53452A"
  dark-on-secondary-container: "#F8E1B2"
  dark-error: "#FFB4AB"
  dark-highlight: "#4A3420"
  dark-cue: "#FFB4A2"
  sepia-background: "#F1E4CC"
  sepia-surface: "#F1E4CC"
  sepia-on-surface: "#3B2E22"
  sepia-on-surface-variant: "#6A5642"
  sepia-highlight: "#E3C48C"
  sepia-cue: "#86301E"
  light-on-error: "#FFFFFF"
  dark-on-error: "#690005"
  light-surface-container: "#F3ECE2"
  dark-surface-container: "#272019"
  light-surface-container-high: "#EDE5D9"
  dark-surface-container-high: "#312923"
typography:
  display:
    fontFamily: "Source Serif 4, Georgia, serif"
    fontSize: "32sp"
    fontWeight: 600
    lineHeight: "40sp"
  headline:
    fontFamily: "Source Serif 4, Georgia, serif"
    fontSize: "24sp"
    fontWeight: 600
    lineHeight: "32sp"
  title:
    fontFamily: "Roboto, Segoe UI Variable, system-ui, sans-serif"
    fontSize: "20sp"
    fontWeight: 500
    lineHeight: "28sp"
  body:
    fontFamily: "Roboto, Segoe UI Variable, system-ui, sans-serif"
    fontSize: "16sp"
    fontWeight: 400
    lineHeight: "24sp"
  label:
    fontFamily: "Roboto, Segoe UI Variable, system-ui, sans-serif"
    fontSize: "14sp"
    fontWeight: 500
    lineHeight: "20sp"
  cue:
    fontFamily: "Roboto Condensed, sans-serif-condensed, sans-serif"
    fontSize: "13sp"
    fontWeight: 700
    lineHeight: "16sp"
    letterSpacing: "0.06em"
  reader:
    fontFamily: "Source Serif 4, Noto Serif, Georgia, serif"
    fontSize: "18sp"
    fontWeight: 400
    lineHeight: "29sp"
rounded:
  xs: "2dp"
  sm: "4dp"
  md: "8dp"
  lg: "12dp"
  full: "999dp"
spacing:
  xs: "4dp"
  sm: "8dp"
  md: "16dp"
  lg: "24dp"
  xl: "32dp"
  xxl: "48dp"
components:
  button-primary:
    backgroundColor: "{colors.light-primary}"
    textColor: "{colors.light-on-primary}"
    typography: "{typography.label}"
    rounded: "{rounded.md}"
    height: "48dp"
    padding: "0 24dp"
  button-play:
    backgroundColor: "{colors.light-primary}"
    textColor: "{colors.light-on-primary}"
    rounded: "{rounded.full}"
    size: "80dp"
  chip-filter:
    textColor: "{colors.light-on-surface-variant}"
    typography: "{typography.label}"
    rounded: "{rounded.md}"
    height: "40dp"
  chip-on-air:
    backgroundColor: "{colors.light-primary-container}"
    textColor: "{colors.light-on-primary-container}"
    typography: "{typography.cue}"
    rounded: "{rounded.full}"
    height: "24dp"
  card-book:
    backgroundColor: "{colors.light-surface}"
    rounded: "{rounded.sm}"
    padding: "8dp"
  reader-sentence-current:
    backgroundColor: "{colors.light-highlight}"
    textColor: "{colors.light-on-surface}"
    rounded: "{rounded.sm}"
    padding: "4dp 8dp"
  reader-cue:
    textColor: "{colors.light-on-surface-variant}"
    typography: "{typography.cue}"
    width: "112dp"
  reader-cue-current:
    textColor: "{colors.light-cue}"
  list-row:
    textColor: "{colors.light-on-surface}"
    typography: "{typography.body}"
    height: "56dp"
    padding: "0 16dp"
  app-bar:
    backgroundColor: "{colors.light-background}"
    textColor: "{colors.light-on-surface}"
    typography: "{typography.title}"
    height: "64dp"
---

# DESIGN.md: Auloud (Player and Scribe)

> **Approved by owner 2026-12-03** (RD0, `docs/plans/V4-Redesign.md`): direction A, On Air. The alternatives are in `docs/design/RD0-directions.md`. Owner answers: bundle Source Serif 4 (about 0.5 MB accepted); speaker names show by default in the reader; first launch follows the system theme; Scribe uses the same fonts as the Player. Still open: the app icon (the concept below stays the brief for final art). Dark-theme tokens use the same names with the `dark-` prefix; components above show the light binding.

## Overview

**World: On Air.** Auloud reads books aloud with a cast: a narrator and character voices. The visual world is the radio play: the script with the speaker's name in the margin, the cast list, the cabinet's cream dial and red-brown bakelite, and one lamp that says what is on air. The world lends type, palette, density and one signature move. It never supplies navigation or controls: those stay standard Material 3 on the Player and standard desktop controls in Scribe.

**Signature move: speaker cues.** In the reader, every dialogue sentence carries its speaker's name in a cue column to its left, in condensed caps. The playing sentence gets the highlight and its cue turns to the cue color. Narration has no cue. Speaker names show by default (owner decision, 2026-12-03); the reader setting can turn them off. When a book has no speaker data, the cue column collapses and the text uses the full measure.

**The lamp.** One "On air" chip, with an 8 dp lamp dot, marks what is playing: on the book screen, on the Now playing bar, and on that book's library card. It never pulses. Only one thing is on air at a time.

**Mode.** Both apps are Operate surfaces (the user completes a task). The reader is a Read surface inside the Player. Clarity, standard affordances and the Tab E budget outrank expression.

**Product rules this design serves** (from `PRODUCT.md`): listening first, never lose the place, works on the weakest target, private and offline, plain language.

## Colors

Three schemes. Light and dark are full Material 3 color schemes for the whole app; sepia applies to the reader surface only (the chrome around it stays light). Schemes are static: no Dynamic Color, since it needs API 31 and the app supports API 24.

| Role | Light | Dark | Sepia (reader) | Job |
|---|---|---|---|---|
| background | #F7F2EA | #16110E | #F1E4CC | screen ground, "script paper" / "walnut" |
| surface | #FFFCF7 | #1E1814 | #F1E4CC | cards, sheets, app bar |
| surfaceVariant | #ECE3D6 | #3A302A | - | hairlines, empty rail segments, input fills |
| onSurface | #221B16 | #EDE0D6 | #3B2E22 | text |
| onSurfaceVariant | #5A4E44 | #D4C3B6 | #6A5642 | secondary text, inactive icons, cues |
| outline | #8C7E72 | #9D8D81 | - | chip and field borders |
| primary | #8E2F1C | #FFB4A2 | - | play button, current chapter segment, primary actions ("bakelite") |
| onPrimary | #FFFFFF | #5C1A0B | - | |
| primaryContainer | #FFDAD0 | #74291A | - | On air chip, selected rows |
| onPrimaryContainer | #3A0A02 | #FFDAD0 | - | |
| secondary | #6B5A33 | #DCC497 | - | heard chapters on the rail, secondary emphasis ("brass") |
| secondaryContainer | #F3E1B6 | #53452A | - | status chips: rendered, partial |
| onSecondaryContainer | #251A00 | #F8E1B2 | - | |
| error | #BA1A1A | #FFB4AB | - | errors only, always with an icon and words |
| highlight | #F6D9A8 | #4A3420 | #E3C48C | the playing sentence ("lamp light") |
| cue | #8E2F1C | #FFB4A2 | #86301E | the playing sentence's speaker cue |

Map the remaining Material roles (tertiary, inverse, surface containers, scrim) from the Material Theme Builder with seed #8E2F1C, then check every pair below. Surface containers step by tone, not by shadow.

Contrast, measured (WCAG 2.x, AA is 4.5:1 for text):

| Scheme | Pair | Ratio |
|---|---|---|
| light | onSurface on background | 15.24:1 |
| light | onSurfaceVariant on background | 7.23:1 |
| light | primary on background | 7.32:1 |
| light | onPrimary on primary | 8.16:1 |
| light | onPrimaryContainer on primaryContainer | 13.23:1 |
| light | onSurface on highlight | 12.46:1 |
| light | cue on background | 7.32:1 |
| light | cue on highlight | 5.99:1 |
| dark | onSurface on background | 14.49:1 |
| dark | onSurfaceVariant on background | 10.96:1 |
| dark | primary on background | 10.98:1 |
| dark | onPrimary on primary | 7.65:1 |
| dark | onPrimaryContainer on primaryContainer | 7.8:1 |
| dark | onSurface on highlight | 9:1 |
| dark | cue on background | 10.98:1 |
| dark | cue on highlight | 6.82:1 |
| sepia | onSurface on background | 10.44:1 |
| sepia | onSurfaceVariant on background | 5.53:1 |
| sepia | onSurface on highlight | 7.84:1 |
| sepia | cue on background | 6.81:1 |
| sepia | cue on highlight | 5.11:1 |

Rules:
- The lamp (primary on a container, or the highlight) means "playing now". Do not use primary as decoration elsewhere.
- Book status uses words plus a chip, never color alone: "Ready", "Partly made", "Live voice", "Not made yet".
- Errors use the error role with an icon and a plain sentence. Red-brown primary and error red never touch.
- No gradients, no transparency over text, no blur.

## Typography

| Role | Face | Size / line | Weight | Use |
|---|---|---|---|---|
| display | Source Serif 4 | 32 / 40 sp | 600 | book title or chapter on the book screen; Scribe page title |
| headline | Source Serif 4 | 24 / 32 sp | 600 | empty-state headings, sheet titles |
| title | Roboto (Player), Segoe UI Variable (Scribe) | 20 / 28 sp | 500 | app bar titles, card titles |
| body | Roboto / Segoe UI Variable | 16 / 24 sp | 400 | UI text, list rows |
| label | Roboto / Segoe UI Variable | 14 / 20 sp | 500 | buttons, chips, times |
| cue | Roboto Condensed (system `sans-serif-condensed` on Android) | 13 / 16 sp, caps, +0.06 em | 700 | speaker cues, On air chip, cover author line |
| reader | Source Serif 4 | 18 / 29 sp default, user range 14 to 28 sp | 400, italic 400 | book text |

- Five UI sizes only. Rank comes from weight and case before size.
- All sizes in sp (Player) or rem (Scribe) so they follow the system font scale. Check at font scale 1.3.
- Reader measure: at most 34 em (about 65 characters); line height 1.6; paragraph gap 6 dp. The cue column is 112 dp on tablets and moves above the sentence (one line, left aligned) under 600 dp width.
- Bundled files (Player, `res/font`): Source Serif 4 Regular, Italic and SemiBold, static, unmodified Adobe 4.005R files (the OFL reserves the name "Source", so no subsetting or renaming). About 0.7 MB; the owner accepted the APK cost (about 0.5 MB, 2026-12-03).
- Licenses: Source Serif 4, SIL OFL-1.1 (Adobe). Roboto and Roboto Condensed are Android system fonts, not bundled in the Player (Apache-2.0 in AOSP); Scribe bundles Source Serif 4 and Roboto Condensed (OFL-1.1, Google Fonts) so it uses the same fonts as the Player (owner decision, 2026-12-03). Segoe UI Variable is a Windows system font referenced by name, never bundled.

## Layout

- 4 dp grid; spacing steps 4, 8, 16, 24, 32, 48 dp.
- Player widths: compact under 600 dp (phone, bottom navigation bar), medium 600 to 840 dp, expanded over 840 dp (tablet landscape, navigation rail). The Tab E in landscape is expanded.
- Book screen (RD5): listen first. Expanded: player pane 400 dp on the left (cover, chapter title, chapter rail, time left, transport, chips), reader on the right. Compact: player on top, "Read along" toggle opens the reader below.
- Library (RD3): cover grid on expanded and medium; columns are whole cover widths (cover 120 dp plus 16 dp gap), never stretched covers. List on compact.
- Chapter rail: one segment per chapter, width proportional to chapter length, 8 dp tall, 2 dp gaps; heard chapters use secondary, the current chapter primary, the rest surfaceVariant. Books with more than about 150 chapters draw the rail as one continuous bar with the current position marked.
- Chapter list rows: fixed columns (number, title, length, status). A state change restyles the status cell only.
- Heard chapters stay in the list, marked "Heard". The book always shows time left.
- Scribe window (minimum 900 x 600): a left rail in workflow order (Books, Cast, Render, Validate, Send to tablet) and one work area. Same spacing scale in px at 100% scaling.

## Elevation & Depth

Flat. Separation comes from 1 dp hairlines (surfaceVariant) and Material tonal surface containers. The only shadow is Material elevation level 1 on the FAB and on sheets while they move; nothing else casts a shadow. No blur, no translucent scrims over text except the standard modal sheet scrim. This is a Tab E rule (GPU budget), not only taste.

## Shapes

- Covers and cards: 4 dp radius, with a 1 dp outline.
- Buttons, filter chips, text fields, dialogs: 8 dp.
- Bottom sheets: 12 dp top corners.
- Play button, On air chip, icon buttons' ripple: full round.
- No notches, cut corners or skeuomorphic radio parts (no dials, grilles or knobs). The radio lends palette, type and the cue, nothing more.

## Components

- **Top app bar**: back arrow, title (title role), up to two actions, overflow. 64 dp. Background, not surface: no shadow when content scrolls under, a 1 dp hairline instead.
- **Play button**: 80 dp round, primary. Pause and play swap the icon only (no morph animation). Transport icon buttons are 48 dp, spaced at least 8 dp.
- **Skip**: previous and next sentence plus 30 s back and forward, as the plan's RD5 says; long-press is never the only way to reach an action.
- **Chips**: speed, sleep timer and Voices as outlined filter chips, 40 dp tall inside a 48 dp touch target.
- **On air chip**: primaryContainer, cue type, 8 dp lamp dot in primary. Shown only while audio plays.
- **Status chip**: secondaryContainer with a word ("Ready", "Partly made", "Live voice", "Not made yet").
- **Reader sentence**: the playing sentence has the highlight background with 4 dp radius and 4 x 8 dp padding; its cue switches to the cue color. Draw the highlight behind the text (`drawBehind`), not as a new layout, to keep scrolling cheap on the Tab E.
- **Jump prompt**: after tapping a sentence, a snackbar-style bar ("Play from here?" with Jump and Cancel), never a dialog.
- **List row**: 56 dp (72 dp with supporting text), leading 24 dp icon, label, supporting text in onSurfaceVariant.
- **Empty state**: headline, one plain sentence, one primary action. Example: "Add your first book" / "Import an EPUB from this tablet, copy a book folder, or receive one from Scribe over Wi-Fi." / "Add book".
- **FAB**: one per screen, only on the Library ("Add book"), opening a sheet with the three sources.
- **Generated cover** (no cover in the book): primaryContainer or secondaryContainer ground (picked by a stable hash of the title), title in Source Serif 4, author in cue type at the foot. Never a stock image.
- **Scribe Cast sheet**: a table, one row per character: cue-type name, voice, "Play sample", line count. The narrator row is first.
- **Icons**: Material Symbols Outlined, weight 400, grade 0, optical size 24 (Apache-2.0). Vendored as vector drawables in the Player (only the 20 to 30 needed, no icon dependency) and as inline SVG in Scribe. Every icon-only button has a content description or aria-label.
- **Motion**: Material standard easing, 150 ms for small state changes, 250 ms for sheets and screen changes (fade-through). No looping or decorative motion. When "Remove animations" is on (animator duration scale 0), every transition is an instant cut. Scribe honors `prefers-reduced-motion`.
- **App icon**: adaptive icon, background primary #8E2F1C, foreground an open book in cream (#FFF4E6 and #FFDAD0) with three rounded sound bars of different heights rising from the gutter (narrator plus two voices), inside the 66 dp safe zone. A monochrome layer of the same glyph for themed icons. Concept in `docs/design/rd0-app-icons.svg`; final art is a separate task. The owner has not answered the icon question (2026-12-03); this concept stays the brief and the icon is still open.

## Do's and Don'ts

Do:
- Keep the reader to one chapter of text in memory, as now.
- Use words with every status color.
- Keep system Back working on every screen and sheet.
- Test every screen in light, dark and sepia (reader), and at font scale 1.3.
- Use plain words: "book", "make audio", "voices"; never "bundle", "render", "sid" or "spool" in user-facing copy.

Don't:
- Don't use blur, shadows above level 1, gradients or translucent layers.
- Don't use Dynamic Color (API 31+) or any API above 24 without a version guard.
- Don't pulse or animate the lamp.
- Don't draw radio hardware (dials, knobs, grilles, tubes) anywhere.
- Don't use colored side stripes on cards or rows to show state.
- Don't add em dashes or arrow characters to UI copy.
