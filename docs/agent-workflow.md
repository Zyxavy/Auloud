# Auloud agent workflow

Apply these rules to every repository change. Paths in command examples are relative to the repository root unless a working directory is specified.

Test device (D-221): Samsung Galaxy Tab A7 10.4 (SM-T500), Android 12 (SDK 31). The original Samsung Galaxy Tab E (SM-T560NU) runs Android 7.1.1 and has about 1.5 GB RAM. Auloud supports English only.

## Hard constraints
**Player**
- `minSdk 24`. Never use APIs above 24 without a version guard. `java.time` is not available on API 24 without desugaring.
- `INTERNET` permission only for the LAN-only Wi-Fi bundle receiver (TR1, D-167); no cloud TTS or other network use. The tablet renders and streams with on-device voices only (System TTS everywhere, Piper packs in `full`); Scribe on the PC stays the multi-voice path.
- Only Apache-2.0/MIT/BSD-compatible dependencies in `core`. No GPL code in `core`; the `full` flavor is GPL-3.0 by decision (D-126 option A) and carries its notices.
- Stream audio; load only one chapter's JSON at a time; assume 1.5 GB RAM.
- Storage goes through the `BundleStorage` interface.

**Scribe**
- Python 3.11+, Windows 11 first. Library holds the logic; the CLI is a thin wrapper.
- Desktop UI: use `scribe-app` (Tauri 2, Svelte 5, TypeScript). Python Scribe owns cast, attribution, spec and validation logic. The UI calls the helper's documented localhost API (`docs/api.md`) and uses `scribe-host` commands for shell jobs. Keep `scribe-ui` buildable for v3 history.
- ffmpeg is run as a separate process, never linked.

**Both**
- Do not change the bundle format without updating the spec first and adding a `DECISIONS.md` entry.
- Never commit copyrighted books or audio. Test content is public domain or self-made.
- Avoid em dashes and right-arrow glyphs.

## Commands
| Task | Command |
|---|---|
| Player verification | `.\scripts\verify.ps1 player` runs driver tests via uv, both JVM suites, lint, release builds, license scans, and manifest checks. `-Quick` runs driver and JVM tests only. |
| Player UI evidence | With approval, add `-Serial emulator-5554` to either Player command to install Core debug and run [the emulator journeys](ui-runbook.md#automated-player-smoke-tests). Substitute the dedicated emulator serial. |
| Desktop verification | `.\scripts\verify.ps1 desktop` checks Svelte, runs Node tests, builds the frontend and debug Rust app, tests the app and host, and runs [Chromium](ui-runbook.md#desktop-ui-evidence). `-Quick` runs Svelte and Node only. |
| Build Player | `gradlew.bat :app:assembleCoreRelease :app:assembleFullRelease` (Windows, in `player/`) |
| Player unit tests | `gradlew.bat :app:testCoreDebugUnitTest :app:testFullDebugUnitTest --no-daemon` (in `player/`) |
| Lint | `gradlew.bat :app:lintCoreDebug :app:lintFullDebug` (in `player/`) |
| Install on tablet | `adb install -r player/app/build/outputs/apk/core/debug/app-core-debug.apk` |
| Logs | `adb logcat -s Auloud:V` |
| Scribe verification | `.\scripts\verify.ps1 scribe` checks for serious Ruff errors, builds a wheel, and runs pytest with the UI extra. Requires uv, ffmpeg, and ffprobe on PATH. |
| Scribe quick check | `.\scripts\verify.ps1 scribe -Quick` runs the same lint check and the architecture, build, and validation tests. |
| Validate a bundle | `uv run scribe validate <bundle-dir>` |
| Rust build/test | `cargo build`, `cargo test` (in `scribe-rs/`) |
| Desktop dev and build | `npm.cmd run tauri dev`, `npm.cmd run tauri build` (in `scribe-rs/scribe-app`) |
| Desktop frontend checks | `npm.cmd run check`, `npm.cmd test`, `npx.cmd playwright test` (in `scribe-rs/scribe-app`) |
| Desktop Rust tests | `cargo test -p scribe-app -p scribe-host` (in `scribe-rs/`) |
| Rust lints/licenses | `cargo clippy --workspace --all-targets -D warnings`, `cargo deny check` (in `scribe-rs/`) |

If Windows PowerShell blocks local scripts, use `powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\verify.ps1 scribe` for this process only. Substitute `player` or `desktop` as needed. Append `-Quick` for the focused tests.

## How to work
1. Work on **one work package at a time**, from the current slice plan. Say which one.
2. Write or update tests with the code. Run the build and unit tests before saying anything is done.
3. **Never claim something is verified on the tablet.** You cannot test screen-off behavior, battery, or Samsung quirks; list these as "needs device test" for the user.
4. Do not add or upgrade dependencies without asking. When proposing one, check its current docs (Context7) for `minSdk 24` support and license.
5. If the spec is ambiguous, or a change would touch the bundle format, stop and ask.
6. Small commits, one per work package: `WPn: short summary`. Omit co-author and generated-by trailers.
7. Tick roadmap checkboxes only for items you actually verified; log decisions and surprises in `docs/DECISIONS.md`.
8. Ask before destructive commands: `git push`, deleting files, `adb uninstall`, `adb shell pm clear`, or any `adb shell` command that writes.

## Skills (in `.opencode/skills/`)
`auloud-bundle`, `android-api24`, `slice-workflow`, `device-test`, `scribe-python`, `rust-ui`.

That project skill directory was absent in the ICM migration checkout. The
rules above and the linked plans are the repository sources for these tasks.
