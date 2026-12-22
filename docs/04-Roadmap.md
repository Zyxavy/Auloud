# Roadmap: Read-Along Audiobook Player

Working doc. Update the status boxes as you go. Relates to `01-PRD.md`, `03-BundleSpec.md` (v1 architecture frozen at `archive/v1/02-ArchitectureV1.md`).

Status key: `[ ]` not started, `[~]` in progress, `[x]` done. Size: S (a few evenings), M (a few weekends), L (longer).

## Ground rules

- Every slice ends with something you can run on the Tab E.
- The bundle format (03) stays fixed across slices. If it must change, change the spec first and bump `spec_version`.
- Do not start the next slice until the "done when" list of the current one is checked.
- Log decisions in `DECISIONS.md` as they happen.

## Slice 0: Foundations (S)

Goal: everything ready so Slice 1 starts clean.

**Tablet (Galaxy Tab E, Android 7.1.1)**

- [x] Developer options enabled (tap Build number 7 times); USB debugging on
- [x] Samsung USB driver installed on the laptop; data-capable USB cable
- [x] `adb devices` lists the tablet as `device` (not `unauthorized`); "always allow" accepted
- [x] Verified on the unit: Android 7.1.1, actual RAM, free internal storage, microSD present with enough free space (about 430 MB per 15-hour book)
- [x] Battery holds a charge for long tests; charger and Bluetooth headset available
- [x] Noted where Samsung's battery-optimization settings live (for WP8)
- [x] microSD read test: put a text file on the card and read it by file path from a test app (decides the WP3 approach)

**Laptop**

- [x] Android Studio (latest stable, bundled JDK), Android SDK platform and platform tools
- [x] Git installed; private repo created; docs 01-09, README and DECISIONS copied into `docs/`
- [x] Python, `uv` and ffmpeg installed (`winget install ffmpeg`)

**Project**

- [x] Repo layout created: `scribe/`, `player/`, `spec/`, `docs/`; `03-BundleSpec.md` copied to `spec/bundle.md`
- [x] Package name chosen (for example `app.auloud.player`)
- [x] Android Studio project created with `minSdk 24`
- [x] Empty app installed and launched on the Tab E

**Test content**

- [x] Two 5-minute chapters from public-domain or self-made audio (no copyrighted audio)
- [x] Hand-made test bundle built per section 9 of the spec, MP3s encoded CBR
- [x] Test bundle copied to the microSD card

> **Closed at Slice 0 start.** Every item above was satisfied before Slice 1
> began and is re-verified by later slices rather than by a Slice 0 box
> tick: the repo layout, `app.auloud.player` on `minSdk 24`, the
> toolchain (Android Studio, JDK 17, Python, `uv`, ffmpeg), the tablet
> identity (Android 7.1.1, about 1.5 GB RAM, microSD), the
> battery-optimization note for WP8, the microSD read test, and the test
> bundle on the card. Evidence: the `v1.0.0` build and the soak in
> `docs/test-log.md`.

**Done when:** a hello-world APK runs on the Tab E, the microSD read test has a known result, and the test bundle is on the card.

## Slice 1: Player shell (M)

Goal: play a bundle with the screen off.

- [x] Import a bundle folder via the folder picker; parse `manifest.json`
- [x] Library screen listing books with cover and title
- [x] Media3 `MediaSessionService` as a foreground service, chapters as a playlist
- [x] Play, pause, seek, next and previous chapter; notification and Bluetooth controls
- [x] Save and restore position (Room)
- [x] First-run battery-optimization prompt

**Done when:**

- [x] The test bundle plays end to end with the screen off for 30+ minutes
- [x] Closing and reopening the app resumes at the same spot
- [x] Lock screen controls work

## Slice 2: Scribe, single voice (M)

Goal: a real EPUB becomes a valid bundle.

- [x] EPUB parse and text cleaning (chapters, headings, paragraphs, italics)
- [x] Sentence splitting
- [x] Single narrator voice synthesis (Kokoro or Piper), sentence by sentence
- [x] Timing collection from one continuous buffer per chapter
- [x] CBR MP3 encoding with ffmpeg; manifest and chapter JSON written
- [x] `scribe validate` implemented
- [x] `scribe build book.epub` works end to end

**Done when:**

- [x] A short public-domain book converts without errors and passes validation
- [x] The bundle imports into the Player from Slice 1 and plays

## Slice 3: Read-along (M)

Goal: three modes with a synced highlight.

- [x] Reader view: blocks and sentences in a `LazyColumn`, headings and italics
- [x] Position ticker (about every 200 ms) mapping audio position to the current sentence
- [x] Highlight and auto-scroll in read + listen mode
- [x] Tap a sentence to seek audio
- [x] Manual scroll pauses auto-follow; "back to now" button
- [x] Mode switching (read only, listen only, read + listen) keeps one shared position
- [x] Speed control and sleep timer

**Done when:**

- [x] Highlight stays within about 300 ms of the audio at start, middle and end of a long chapter
- [x] Switching modes never loses your place
- [x] Memory stays stable during a 1-hour session

## Slice 4: Multi-voice (M to L)

Goal: distinct narrator and character voices.

- [x] Dialogue detection (straight and curly quotes, multi-paragraph quotes)
- [x] Rule-based speaker attribution ("said X", nearest name, two-person alternation)
- [x] Draft `cast.yaml` generated, hand-editable, then used for rendering
- [x] Voice palette chosen (narrator plus 3-5 characters)
- [x] Per-character speed/pitch offsets
- [x] Manifest `voices` map filled in; speaker stored per sentence

**Done when:**

- [x] A dialogue-heavy chapter sounds clearly different for narrator and characters
- [x] Mislabelled speakers can be fixed by editing `cast.yaml` and re-running, with no code changes

## Slice 5: Complete pass (M)

Goal: fit for a full novel and daily use.

- [x] PDF support: PDF to clean text on the PC with v1.1 page marks (JVM/unit verified CP5-CP7; rendered Page view deferred to v1.1 per D-046)
- [x] Chapter navigation screen (JVM verified CP3)
- [x] Error handling: bad chapter skipped with a message, missing files, low storage (JVM verified CP4)
- [x] Player-side validation on import (JVM verified CP4)
- [x] Battery whitelist flow tested on the Tab E
- [x] Full-novel soak test (see below)
- [x] README and setup instructions (written in CP10; fresh-follow on real hardware confirmed by the user)

Automated evidence (no device claimed): CP3 chapter list + jump (JVM suite green); CP4 import validation + skip notices + storage-loss pause (JVM suites green); CP5 PDF extraction incl. scanned-fail + determinism (unit); CP6 spec 1.1 + pdf-golden contract both suites; CP7 Text view reader path + page lookup (JVM); CP8 release APK `1.0.0` minified with no INTERNET; CP9 clean `uv` install builds a short bundle end to end. Device remainder for the user: battery-whitelist flow, eject-and-reinsert pause/resume, bad-bundle import on device, read + listen on a real PDF with memory stability, Slice 1-4 smoke on the release build, licenses screen legibility, launcher icon render, sideload + upgrade-install, README fresh-follow zero to playing book, full soak below.

## Slice 6: Scribe Web UI (merged into the v1.0.0 release line)

Goal: `scribe ui` covers ingest, cast review, render, validate and tablet hand-off in a localhost web app; the CLI stays the headless interface. Plan: `docs/archive/v1/plans/Slice6.md`.

- [x] UI1 library: events, chapter/page ranges, `plan_build`, cooperative stop, per-book lock, `--device`, spec 1.2 range bundles (482 baseline untouched, 498 green)
- [x] UI2 server skeleton: `scribe[ui]` extra, 127.0.0.1-only + Host check + per-run token + traversal guards, doctor row (531 green)
- [x] UI3 books and book detail
- [x] UI4 job runner and jobs tray (unit/API verified: 17 new job tests + route list green, full suite green; tray visuals and browser-closed build left for the user)
- [x] UI5 render step with ranges and preflight (API verified: 10 new render tests + route list green, full suite 578 green; picker/preflight/start/pause/resume/delta-rebuild visuals left for the user in Edge)
- [x] UI6 cast view with audition and overrides (API verified: 20 new cast tests + route list green, full suite 598 green; table/audition/override/conflict visuals left for the user in Edge)
- [x] UI7 voices view and audition service (API verified: 17 new voices tests + route list green, full suite 615 green; grid/play/regenerate/coalescing visuals left for the user in Edge)
- [x] UI8 validate and transfer (API verified: 12 new transfer tests + route list green, full suite 627 green; validate-now/drive-picker/copy-progress/verified-tick/record/chip plus the tablet Player import left for the user in Edge)
- [x] UI9 design system and polish (tokens/contrast/component/offline: 8 new design tests green, full suite 635 green + ruff clean; 3-browser runbook + zoom/keyboard/dark left for the user in Edge/Chrome/Firefox)
- [x] UI10 tests and hardening (API/security/SSE/state-machine: 22 new hardening tests green, full suite 657 green + ruff clean; no model load, no slowdown to existing suites; browser runbook untouched, no UI bugs found)
- [x] UI11 docs and acceptance (agent docs half done 2026-10-05: spec saved as `docs/archive/v1/14-ScribeWebUI-Spec.md`, README Web UI + walkthrough, UI dep licenses re-verified, D-061 with the D1-D8 map, test-log UI1-UI10 block; user acceptance 2026-10-05: "mostly complete and good enough", acceptance fixes landed as D-062/D-063 + collapsible UI commits)

**Done when (v1 release criteria):** the soak test passes.

### Soak test (v1 acceptance)

- [x] Novel converted on the PC and copied to the tablet (2-chapter C&P per CP2 scope + a real PDF, not a 10-hour novel)
- [x] Listened over several days, with long screen-off stretches, in all three modes
- [x] No app kills; no crashes
- [x] Resume is correct after every restart
- [x] Sync spot-checks pass in early, middle and late chapters
- [x] Battery drain during screen-off playback is acceptable

All user-verified on the Tab E 2026-10-05, logged in `docs/archive/v1/soak-log.md` (verdict: pass).

## Backlog (v1.1)

- LLM speaker attribution via Ollama for ambiguous lines
- Real EPUB rendering with original layout
- PDF Page view (`PdfRenderer`, one page at a time) as a Text/Page reader option
- Wi-Fi transfer from PC to tablet
- Bookmarks and highlights
- Themes, font size and line spacing options
- Auto-drafted cast from character frequency

## v2

Embed the EPUB/PDF in the app so the device runs its own TTS (Kokoro or Piper).

*Status: shipped as Player `2.1.6` (Slices 9-13 device-passed; tag `v2.1.6` at `d678ef1`, which supersedes the stale `v2.1.0` tag that had pointed at `dcd43f4` before the ST7 fixes). Detail lives in `docs/archive/v2/09-V2Roadmap.md`.*

- [x] Benchmark spike first: measure real-time factor of Piper and Kokoro on target devices
- [x] Engine interface so voices are pluggable
- [x] On-device tagging with rules
- [x] Background render (no charger requirement, D-130); streaming synthesis for immediate listening
- [x] Decide licensing impact of bundling espeak-ng

## v3

Scribe desktop app (D-133, amended by D-147): a native Rust UI (`scribe-rs/`, toolkit egui per D-159) drives the packaged Python Scribe over its documented localhost API, on Windows 11. The Python Scribe stays canonical, the full-logic Rust rewrite is cancelled (Tauri became the plan later, see the update below); the UI honors `spec/` unchanged. **Shipped as `v3.0.0` (2026-10-26, tag on `dev/v3`)**: Slices 14-22 closed, portable zips built, NOTICE/SBOM/licenses generated, soak run good. Windows only (D-190); clean machine documented setup only (D-157). Full plan: `docs/archive/v3/10-V3Roadmap.md`.

**Update 2026-12-06 (D-222, D-223):** the active Scribe desktop UI is the Tauri 2 app (`scribe-rs/scribe-app`, shell library `scribe-rs/scribe-host`). TS14 closed the parity gaps and retired the egui app. Its crate stays buildable, and the text above describes the v3.0.0 release.

### V4 desktop work (D-222 to D-227)

Tauri shell (D-222, D-223, D-227; plan: `docs/plans/V4-TauriShell.md`):

- [ ] TS1 walking skeleton (Tauri 2 shell, Svelte 5 frontend, Books screen) with the owner gate on idle RAM, cold start and Narrator
- [x] Screen parity with the egui app, one screen per task
- [x] Shell library `scribe-host` (helper lifecycle, models download, Wi-Fi send, settings) moved out of `scribe-ui` with its tests
- [x] Scribe styling from the approved DESIGN.md, with system light and dark themes (TS15)
- [x] egui retirement at parity (TS14): `scribe-ui` marked abandoned, code and history kept

Installer and first run (D-225; plan: `docs/plans/V4-Installer.md`):

- [x] NSIS per-user installer built by Tauri, with the CPU helper bundle and the WebView2 bootstrapper
- [x] First-run Kokoro model download with the pinned size and SHA-256 checks
- [x] GPU opt-in through a `gpu-setup` helper job and an overlay folder
- [ ] GitHub Releases with the installer and the Player APK, and sideload steps
- [ ] SignPath Foundation application deferred. [IN8 follow-up tasks](plans/V4-Installer.md#in8-signpath-foundation-application-pack-routine-haiku-prepares-owner-applies)
- [ ] Clean Windows 11 machine install test

Casting (D-226; plan: `docs/plans/V4-Casting.md`):

- [x] Re-anchor the Crime and Punishment gold to the Standard Ebooks edition
- [x] Pride and Prejudice gold (about 150 lines, blind-labelled)
- [x] Baseline measurement of the five rules with `dev/eval_speakers.py --predictor mv4-real`
- [~] Version 6 improves continuation and speech tags. Further rule fixes need measured gains.
- [x] Attribution review in Overrides with speaker colors, search, filters, and reassignment
- [x] Optional local LLM CLI and measured pilot. [Pilot report](perf/local-speaker-suggestions-2026-12-09.md)
- [x] Opt-in local suggestions with explicit review. [Measured corrections and regressions](perf/local-speaker-review-2026-12-13.md)

Player platforms (D-224):

- [~] Native Swift [iOS feasibility app](../ios/README.md). Build, signing, and iPad acceptance remain open.

## v4

Scribe rendering

- [x] [WP1](https://github.com/Zyxavy/Auloud/issues/51) Resume chapters safely after failed speech or interrupted encoding ([D-243](DECISIONS.md#d-243-verify-the-audio-take-before-resuming-a-scribe-chapter), [range regression](../scribe/tests/test_resume_range.py))
- [~] [WP2](https://github.com/Zyxavy/Auloud/issues/52) Ship the release orchestrator and show backend selection in Jobs. [Native Windows checks](plans/V4-Installer.md#wp2-desktop-rendering) passed in an isolated layout. Clean-machine installation remains open.
- [~] [WP3](https://github.com/Zyxavy/Auloud/issues/53) Measure [desktop range rendering](perf/desktop-ranges.md) through first validated chapter and final export. Repeat on an installer-provisioned GPU machine.
- [x] [WP4](https://github.com/Zyxavy/Auloud/issues/54) Bound GPU work and retained chapter audio. [Five paired desktop trials](perf/dispatch.md) kept fixed dispatch as the default.
- [x] [WP5](https://github.com/Zyxavy/Auloud/issues/55) Validate [private chapters during synthesis](perf/chapter-pipeline.md) and publish the complete range in source order.
- [x] [WP6](https://github.com/Zyxavy/Auloud/issues/56) Keep separate range exports, [reuse verified speech](perf/speech-reuse.md) and preview the cost of cast changes.
- [x] [WP7](https://github.com/Zyxavy/Auloud/issues/57) [Review suspicious speech](perf/speech-review.md) before export and retry individual sentences.
- [x] [WP8](https://github.com/Zyxavy/Auloud/issues/58) [Listen during rendering](perf/listen.md) and prioritize a selected source chapter.
- [x] [WP9](https://github.com/Zyxavy/Auloud/issues/59) [Preview pacing and pronunciation](perf/narration.md) and save settings for later ranges.

Android platform work (D-133), next up after v3:

- [x] Target SDK 36, handle refused service starts, and remember notification denial
- [~] Android 12 tablet and Android 15 emulator exercised. Android 16 device checks remain open.
- [ ] Revisit `minSdk` and the tablet-only assumptions
- [x] Live word-level highlighting with engines that supply range callbacks (API 26+)
- [x] Recorded word-level highlighting with a [separate timing import](ui-runbook.md#recorded-word-highlighting) and sentence fallback
- [ ] Scribe on Android (placeholder; Tauri mobile targets are unproven)

### Android Player PDF reader and screen-off speech (L)

Open a local PDF before full import, select text on the original page and listen with the screen locked. [Detailed plan](plans/PlayerPdfReader.md) and [GitHub tracker #83](https://github.com/Zyxavy/Auloud/issues/83).

- [~] [PDF1](https://github.com/Zyxavy/Auloud/issues/84) Measure PDF opening, speech startup and text placement ([initial baseline](perf/player-pdf1.md))
- [~] [PDF2](https://github.com/Zyxavy/Auloud/issues/85) Open the first or saved page before full import ([tablet evidence](perf/player-pdf2.md))
- [ ] [PDF3](https://github.com/Zyxavy/Auloud/issues/86) Add continuous scrolling, page turns and zoom
- [ ] [PDF4](https://github.com/Zyxavy/Auloud/issues/87) Select text and map sentences onto original pages
- [ ] [PDF5](https://github.com/Zyxavy/Auloud/issues/88) Stream from a selected sentence and follow speech on the PDF
- [ ] [PDF6](https://github.com/Zyxavy/Auloud/issues/89) Keep PDF speech running with the screen locked
- [ ] [PDF7](https://github.com/Zyxavy/Auloud/issues/90) Unify PDF reading, listening and generation in the library
- [ ] [PDF8](https://github.com/Zyxavy/Auloud/issues/91) Save PDF highlights, notes and bookmarks and search offline
- [ ] [PDF9](https://github.com/Zyxavy/Auloud/issues/92) Verify PDF performance, compatibility and screen-off endurance

Acceptance on the Tab A7 includes a 1,000-page document, a two-hour screen-off listening run and correct resume on unlock. Proposed median targets are under one second to show a local page and under two seconds to hear a warm voice. On API 31, placement assertions passed with damaged pages excluded, and the preview rendered page 900 before extraction finished. API 24, first legible page timing, audible onset, provider recovery and the two-hour run remain open.

## Risks to watch per slice

| Slice | Watch for |
| --- | --- |
| 1 | Samsung killing the service; MP3 seek accuracy |
| 2 | Timing drift; espeak/phonemizer install problems |
| 3 | Highlight lag; RAM on long chapters |
| 4 | Speaker misattribution; voice fatigue |
| 5 | Messy PDFs; storage limits on the tablet |
