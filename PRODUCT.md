# Product

<!-- impeccable:product-schema 1 -->

## Platform

android

(The Player is a native Android app. Scribe UI, also in redesign scope, is a Windows desktop app. The plan is Tauri 2 with a Svelte 5 + TypeScript frontend (`scribe-rs/scribe-app`, D-222); the egui app in `scribe-rs/scribe-ui/` stays the shipped app until the Tauri app reaches parity (D-223). Material 3 rules apply to the Player only.)

## Users
Primary: webnovel and ebook listeners who want free, offline, private audiobooks of the books they already own. The redesign targets a public release, so a first-time, non-technical user must be able to import a book and start listening without help. The project owner (personal use on a Samsung Galaxy Tab E) remains the first user and the test device owner.

## Product Purpose
Auloud turns EPUB and PDF ebooks into audiobooks. Scribe, on a PC, renders the best multi-voice audio (a narrator plus character voices) into a book bundle. The Player, on an Android tablet, plays the bundle with read-along text: the current sentence is highlighted, tapping a sentence jumps the audio, and reading and listening share one saved position. The Player can also import an EPUB directly and read it aloud with on-device voices. Success means a full novel listened to across several days with the screen off, no app kills, and a correct resume.

## Positioning
Multi-voice audiobooks of your own books that run fully offline on an old tablet. Synthesis happens locally (PC for multi-voice, the tablet for System TTS or Piper), no account or cloud, and the same position follows you between reading and listening.

## Operating Context
- The main use is listening with the screen off. Reading along with the highlight is occasional.
- Target device: Samsung Galaxy Tab E (SM-T560NU), 9.6" 1280x800 tablet, Android 7.1.1, about 1.5 GB RAM, and slow. Layouts must work on a tablet first, as well as on phones.
- Books arrive by EPUB import on the tablet, by copying a bundle folder (USB or microSD), or by LAN Wi-Fi transfer from Scribe.
- Scribe workflow on the PC: ingest a book, review the cast (speakers to voices), render, validate, send to the tablet.

## Capabilities and Constraints
- Player: `minSdk 24`, Kotlin, Jetpack Compose, Material 3, Media3. Core flavor Apache-2.0-compatible only; full flavor GPL-3.0 (Piper). No new dependencies without owner approval.
- Network: INTERNET only for the LAN Wi-Fi receiver (D-167). More voices come from Android voice apps (D-220), not in-app downloads.
- Memory: stream audio, load one chapter's text at a time.
- Book modes: Listen, Read, Read + Listen; rendered, unrendered (live TTS streaming) and partially rendered books.
- Scribe UI: planned Tauri 2 app with a Svelte 5 frontend that talks to the canonical Python helper over the localhost API; no product logic in Rust or TypeScript (AGENTS.md). The egui window is the shipped app until parity.
- Undecided: navigation library (the Player uses a hand-rolled screen switch today), icon set beyond `material-icons-core`, app icon and logo.

## Brand Commitments
Name: Auloud. No logo, palette or typeface is committed yet. Scribe UI vendors Source Serif 4 for titles (OFL-1.1); that is the only existing type asset.

## Evidence on Hand
No testimonials, users, press or benchmarks exist. Test content must be public domain or self-made; never ship or commit copyrighted books in screenshots or fixtures.

## Product Principles
1. Listening first: the screen-off audio path is the product; everything else must not get in its way.
2. Never lose the place: one shared position across modes, and no accidental tap or Back press costs the reader their spot.
3. Works on the weakest target: every screen stays fast and legible on a 2016 tablet with 1.5 GB RAM.
4. Private and offline by default: no accounts, no cloud, no telemetry.
5. Plain language: a first-time user understands every screen without knowing what a bundle, render or sid is.

## Accessibility & Inclusion
Long listening sessions and reading in bed: a first-class dark theme, text that follows the system font scale, 48 dp touch targets, and TalkBack labels on every control.
