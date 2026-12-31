# Auloud v4.1.0: Scribe 4.1.0 for Windows and Player 2.3.0 for Android

Draft release notes prepared from [docs/release.md](release.md). Before publishing the GitHub Release, fill in the release commit hash, build and sign the final artifacts with `stage-release.ps1`, and replace the SHA-256 placeholders with the generated `SHA256SUMS.txt` entries.

## Downloads

- Auloud Scribe 4.1.0 for Windows 11 x64 (`Auloud-Scribe-4.1.0-x64-setup.exe`)
- Auloud Player 2.3.0 core APK (`Auloud-Player-2.3.0-core.apk`)
- Auloud Player 2.3.0 full APK with Piper and Kitten voices (`Auloud-Player-2.3.0-full.apk`)
- `SHA256SUMS.txt`, `Scribe-licenses.zip`, and component license and notice files

## Android setup

Download one APK. Choose **Core** for Android system voices (Apache-2.0, smaller download) or **Full** for offline Piper and Kitten neural voices (GPL-3.0). Compare its SHA-256 hash with `SHA256SUMS.txt`. Open the APK in Files. If Android prompts you, allow this file manager to install unknown apps, then choose **Install**. Turn that permission off again after installation. For an update, install over the existing app to keep your library and reading progress.

## Windows setup

Compare `Auloud-Scribe-4.1.0-x64-setup.exe` against `SHA256SUMS.txt`. Windows may warn that the publisher is unknown because builds are currently unsigned. If the SHA-256 hash matches and you trust this release, choose **More info**, then **Run anyway**. If WebView2 is missing, Windows setup downloads it from Microsoft. Open Auloud Scribe after installation, choose **Continue**, and click **Download voices**. Both Kokoro files must show **Verified** before you click **Play sample**.

## Optional NVIDIA rendering

CPU rendering is available with the standard install. On a compatible NVIDIA PC, open **Settings**, review and accept **Read the NVIDIA CUDA license**, check **I accept the NVIDIA CUDA license**, and click **Install GPU support**. The CUDA packages download about 1.73 GB and use about 2.7 GB after installation. Click **Restart helper** when prompted.

## Changes since v4.0.0

### Auloud Scribe 4.1.0 (Windows desktop and CLI)

- Aligned Scribe desktop, Python helper, and Rust orchestrator versions to `4.1.0`.
- Added guided first-run voice setup with Kokoro download progress, cancel and retry, verification, sample playback, and quick book import.
- Added automatic local Wi-Fi tablet discovery (`Find tablet`), cancellable streaming Wi-Fi uploads, delivery receipts by export revision, and verified USB or folder transfers with rollback.
- Added generated covers, readable voice names, single-click preflight, drag-and-drop book import, and narration pacing and pronunciation preview.
- Added compact tablet exports (`--codec opus` and `--omit-source`, bundle spec 1.3), private chapter validation, and single-finding speech review and retry.
- Added a versioned JSON CLI contract (`scribe doctor`, `draft`, `build`, `review`, `send`, `cache`) for headless automation.

### Auloud Player 2.3.0 (Android)

- Aligned Android Player package version to `2.3.0` (`versionCode 12`) across both Core and Full builds.
- Redesigned the library, book details, and PDF reader with Auloud On Air themes, collapsible sidebar, and shared playback controls.
- Added original PDF reading with instant preview before import finishes, text selection, sentence-following speech, resume at the last audible sentence, bookmarks, highlights, and offline page search.
- Added Piper Joe Medium narration alongside Piper Lessac Medium (Balanced) and Kitten Nano FP32 (High) downloads in Player Full, plus voice search, favorites, and Wi-Fi voice-pack receiving.
- Added live speech tracking in original EPUB and PDF views and improved Android TTS reuse and startup performance.

## SHA-256 checksums

Replace with the exact lines produced by `scribe-rs/scribe-app/scripts/stage-release.ps1`:

```text
<paste SHA256SUMS.txt here before publishing>
```

## Code signing policy

See the [Auloud code signing policy](https://github.com/Zyxavy/Auloud#code-signing-policy) for signing and privacy details.

## Source and licenses

- Source: tag `v4.1.0` (`<fill release commit SHA>`)
- Licenses and notices: `Scribe-licenses.zip`, `Scribe-LICENSE.txt`, `Player-core-LICENSE.txt`, `Player-core-NOTICE.txt`, `Player-full-LICENSE.txt`, and `Player-full-NOTICE.txt` attached to this release.
