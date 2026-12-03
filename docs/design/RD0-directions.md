# RD0: design directions for owner review

Status: resolved 2026-12-03. The owner chose direction A, On Air (D-229); `DESIGN.md` at the repo root is approved. Answers: bundle Source Serif 4 (about 0.5 MB accepted); speaker names show by default; first launch follows the system theme; Scribe uses the same fonts as the Player; app icon not answered (the A concept stays the brief, still open). The rest of this page is kept as the record of the choice.

How this was made: the `/impeccable` new-work flow (replacement world, Operate mode, current UI as the anti-reference). The flow normally opens an interactive decision page and waits for your click. You were not in this session, so this file replaces that page. No direction was locked by the agent.

Everything below honors the plan's Tab E rules in all three directions: no blur, no shadows above Material elevation level 1 (separation comes from 1 dp outlines and tonal surfaces), static color schemes (no Dynamic Color, it needs API 31), sp type, 48 dp touch targets, short Material motion that turns off with "Remove animations".

## Mocks

Each mock is the same screen: the Player book screen ("listen first", RD5) on a landscape tablet at 960 x 600 dp, dark theme, with read-along beside the controls. Text is Jane Austen, *Pride and Prejudice* (public domain); chapter count is real, the time left is made up.

| A: On Air | B: Night Lamp | C: Pocket Paperback |
|---|---|---|
| ![A](rd0-a-on-air.png) | ![B](rd0-b-night-lamp.png) | ![C](rd0-c-paperback.png) |

App icon concepts: ![icons](rd0-app-icons.png) (source: `rd0-app-icons.svg`). Mock sources are the `.html` files next to each picture.

## Side by side

| | A: On Air (recommended) | B: Night Lamp | C: Pocket Paperback |
|---|---|---|---|
| World | A radio play: the cast list, the script with speaker cues in the margin, the on-air lamp | Reading in bed at night: a lamp, a dark room, a ribbon bookmark | The pocket paperback: color bands, cream stock, a sans title |
| Signature move | Speaker cues in the reader margin, named like a radio script; one "On air" lamp marks what is playing | One marigold ribbon marks your place everywhere: cover, chapter list, reader, scrubber | Generated three-band covers for books that have none (most EPUB webnovels) |
| Light | cream paper, red-brown primary | warm white, dark gold primary | cream, burnt orange primary |
| Dark | walnut black, coral primary | night blue-black, marigold primary | warm black, peach primary |
| Book type | Source Serif 4 (OFL-1.1) | Literata (OFL-1.1) | Source Serif 4 (OFL-1.1) |
| UI type | Roboto (system), Roboto Condensed caps for cues (system on Android, bundled in Scribe) | Roboto (system) | Fira Sans (OFL-1.1, bundled) |
| Shape | small radii: 4 dp cards, 8 dp buttons, round play | soft: 12 to 16 dp, pill chips, ribbon notch | square: 2 dp covers, 4 to 8 dp controls |
| Icons | Material Symbols Outlined, weight 400 | Material Symbols Rounded, weight 400 | Material Symbols Sharp, weight 400 |
| App icon | open book with three sound bars of different heights (narrator plus two voices), cream on red-brown | book with a marigold ribbon whose notch holds a play mark, on night blue | three-band tile with a play mark in the cream band |
| Scribe fit | strong: Cast is a cast sheet, Render is "recording" | fair: shared palette, little Scribe-specific | fair: covers help the Books list |
| New font weight in the APK | about 0.4 to 0.6 MB (Source Serif 4, three static styles) | about 0.4 to 0.6 MB (Literata) | about 0.8 to 1 MB (Source Serif 4 plus Fira Sans) |
| Honest risk | the speaker cues need speaker data; System TTS books without dialogue marking show plain text (the cue column collapses) | familiar: night reading apps (Kindle, Libby) already look close to this | covers can look like a Penguin pastiche; the strongest color sits on covers, not on controls |

## A: On Air (assigned by the roll, recommended)

Auloud's difference from every other reader is the cast: a narrator and character voices. A radio play is the tradition that already shows a cast in print, with the character's name in the margin and their line beside it. In the reader, each dialogue sentence carries its speaker's name in a narrow cue column; the playing sentence gets a lamp-colored highlight and its cue turns to the primary color. A single "On air" chip with a lamp dot marks what is playing (the book screen, the Now playing bar, the library card). The palette is the radio cabinet: cream script paper and red-brown bakelite by day, walnut black and coral at night, with brass as the secondary. Scribe uses the same language with more room: Cast becomes a cast sheet (character, voice, sample), Render reads as a recording session. This direction gives the read-along a job (who is speaking) instead of decoration, and it ties the two apps together.

| Role | Light | Dark | Sepia (reader) |
|---|---|---|---|
| background | #F7F2EA | #16110E | #F1E4CC |
| surface | #FFFCF7 | #1E1814 | #F1E4CC |
| onSurface | #221B16 | #EDE0D6 | #3B2E22 |
| onSurfaceVariant | #5A4E44 | #D4C3B6 | #6A5642 |
| primary | #8E2F1C | #FFB4A2 | - |
| primaryContainer | #FFDAD0 | #74291A | - |
| secondary | #6B5A33 | #DCC497 | - |
| highlight | #F6D9A8 | #4A3420 | #E3C48C |
| cue | #8E2F1C | #FFB4A2 | #86301E |

Raises taken from the catalog challengers the roll dealt (all six were declined as worlds, see below; each lent one discipline):
- From the split-flap board: chapter rows keep fixed columns; a state change (rendered, partial, live, not yet made) restyles the status cell only, nothing moves.
- From the timetable slide rack: rank comes from weight and case before size; the UI uses five type sizes.
- From the dense Japanese web module: containers are separated by 1 dp hairlines, not shadows (this also suits the Tab E).
- From the jet-age ticket wallet: nothing disappears, it is marked. Heard chapters stay in the list as "Heard", and the book always shows what remains (time left).
- From the acetate tab manual: the chapter rail under the cover is drawn to scale, one segment per chapter, width by chapter length.
- From the Crouwel grid specimen: the library grid reflows by whole columns of one cover width, never by stretching covers.

## B: Night Lamp (the agent's own top-ranked candidate)

The product's main scene is a person in bed with the screen off, and its second principle is "never lose the place". Night Lamp turns that into one object, a ribbon bookmark in marigold. The ribbon hangs from the cover at the book's progress, marks the current chapter in the chapter list, sits in the reader margin next to the playing sentence, and is the thumb of the scrubber. The dark theme is the lead scheme: a night blue-black ground, Literata (Google's reading face for Play Books) for the book text, and marigold as the only warm color, so the screen is dim and calm at 2 a.m. The light theme is warm white with a dark gold primary. It is the safest direction to build and to read, and that is also its risk: it sits close to existing night-reading apps.

| Role | Light | Dark | Sepia (reader) |
|---|---|---|---|
| background | #FAF7F2 | #11131A | #F3E7D3 |
| surface | #FFFFFF | #191C24 | #F3E7D3 |
| onSurface | #1E1C19 | #E4E2E9 | #3A2F23 |
| onSurfaceVariant | #4F4A42 | #C2C5D3 | #665644 |
| primary | #7A5600 | #F5BF48 | - |
| primaryContainer | #FFDEA6 | #5D4200 | - |
| secondary | #3F5A7A | #A8C8F0 | - |
| highlight | #FFE9BE | #3A3322 | #EBCF95 |
| cue | #7A5600 | #F5BF48 | #7A5100 |

## C: Pocket Paperback

The pocket paperback is the cheap, portable book that made reading common, and its three color bands are the most recognized book design in print. Most webnovel EPUBs have no cover, so the library today is rows of placeholders. Pocket Paperback generates a three-band cover for any book without one (band color from a fixed palette of six, picked by a stable hash of the title), and uses the same band layout for the Now playing bar. Controls are square and plain; Fira Sans gives the UI a humanist voice close to the old Gill Sans covers. It is the most visual library of the three, and the least specific to listening.

| Role | Light | Dark | Sepia (reader) |
|---|---|---|---|
| background | #FBF6EC | #1A1612 | #F2E5CF |
| surface | #FFFFFF | #221D18 | #F2E5CF |
| onSurface | #1D1B18 | #ECE0D6 | #3A2D20 |
| onSurfaceVariant | #504539 | #D7C3B5 | #675442 |
| primary | #A04100 | #FFB68E | - |
| primaryContainer | #FFDBC9 | #7A3000 | - |
| secondary | #00696B | #8BD2D1 | - |
| highlight | #FFE0C8 | #4B3322 | #EDC9A2 |
| cue | #A04100 | #FFB68E | #933C00 |

## The standing exit

Plain Material 3 baseline: the default Material purple scheme (or one brand color through the Material theme builder), Roboto throughout, Material Symbols Outlined. It is always an option and the cheapest to build; it is not recommended because it does nothing to make Auloud recognizable, and RD0 exists to replace the current look, which is close to this already.

## Catalog challengers dealt by the roll (all declined)

The impeccable roll dealt six reference worlds. Each was fused with Auloud's facts and judged on two axes, audience identification and product clarity. All six lost both against direction A, mostly because they ask for density, motion or rake that hurts a first-time user on a slow tablet. Each still lent one discipline (listed under A).

| Challenger (catalog id) | Verdict | Kept |
|---|---|---|
| Split-flap concourse board (`signals-instruments-split-flap-concourse`) | declined | fixed columns, state restyles a cell |
| Timetable slide rack (`rw-timetable-slide-rack`) | declined | rank by weight and case, few sizes |
| Japanese high-density web (`japanese-high-density-web`) | declined | hairlines instead of shadows |
| Jet-age ticket wallet (`vernacular-ephemera-jet-age-ticket-wallet`) | declined | heard chapters stay, time left always shown |
| Manual acetate tab board (`rw-manual-acetate-tab-board`) | declined | chapter rail drawn to scale |
| Crouwel grid specimen (`crouwel-grid-specimen`) | declined | grid reflows by whole cells |

## Licenses

| Asset | License | Where |
|---|---|---|
| Source Serif 4 | SIL OFL-1.1 | A and C; already vendored in Scribe |
| Literata | SIL OFL-1.1 | B |
| Fira Sans | SIL OFL-1.1 | C |
| Roboto, Roboto Condensed | system fonts on Android (not bundled); Apache-2.0 in AOSP, OFL-1.1 on Google Fonts | Player UI; Roboto Condensed bundled in Scribe for A (OFL-1.1) |
| Segoe UI Variable | Windows system font, used by name only, never bundled | Scribe UI text |
| Material Symbols | Apache-2.0 | icons, vendored as vector drawables (Player) and inline SVG (Scribe) |

All of these are compatible with the `core` flavor (Apache-2.0) and with Scribe (AGPL-3.0-or-later). OFL fonts must ship with their license text; RD1 adds the entries to `docs/08-Licenses.md` and the in-app Licenses screen.

## Questions for the owner

1. Which direction: A On Air, B Night Lamp, C Pocket Paperback, or the plain Material baseline?
2. Bundled book font: is about 0.5 MB more in the APK fine for a bundled reading face (Source Serif 4 for A and C, Literata for B), or should the reader use the system serif (Noto Serif) and keep the brand face only for titles?
3. Speaker cues (A only): should the reader show speaker names next to dialogue by default, or only when "dialogue marking" is on in Reading settings? System TTS books have dialogue marking but no named characters; should their cues read "Dialogue" or stay empty?
4. App icon: keep the concept of the chosen direction as the brief for final art, or do you have a mark you want?
5. Which theme leads on first launch: follow the system (current plan) or start dark because the main use is at night?
6. Scribe: should the Tauri app follow the same palette and fonts exactly, or keep Segoe UI for all UI text and use the brand only for titles and accents?
7. Approve `DESIGN.md` as written (after any changes from the answers above), which opens RD1?
