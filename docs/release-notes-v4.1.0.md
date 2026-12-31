# Auloud v4.1.0: Scribe 4.1.0 for Windows and Player 2.3.0 for Android

## Downloads

- Auloud Scribe 4.1.0 for Windows 11 x64 (`Auloud-Scribe-4.1.0-x64-setup.exe`, 191.5 MB)
- Auloud Player 2.3.0 core APK (`Auloud-Player-2.3.0-core.apk`, 6.7 MB)
- Auloud Player 2.3.0 full APK with Piper and Kitten voices (`Auloud-Player-2.3.0-full.apk`, 58.7 MB)
- `SHA256SUMS.txt`, `Scribe-licenses.zip`, and component license and notice files

## Android setup

Download one APK. Choose **Core** for Android system voices (Apache-2.0, smaller download) or **Full** for offline Piper and Kitten neural voices (GPL-3.0). Compare its SHA-256 hash with `SHA256SUMS.txt`. Open the APK in Files. If Android prompts you, allow this file manager to install unknown apps, then choose **Install**. Turn that permission off again after installation.

Player 2.3.0 is signed with the release certificate `CN=Auloud Player, O=Auloud` (SHA-256 `361b717ea399749492f37d910fd76dab2185843b342c8948b055b4302e00d017`). If you previously installed `v4.0.0`, uninstall the older APK before installing `2.3.0` because `v4.0.0` used a local test key. Future releases signed with this release key upgrade in place.

## Windows setup

Compare `Auloud-Scribe-4.1.0-x64-setup.exe` against `SHA256SUMS.txt`. Windows may warn that the publisher is unknown because builds are currently unsigned. If the SHA-256 hash matches and you trust this release, choose **More info**, then **Run anyway**. If WebView2 is missing, Windows setup downloads it from Microsoft. Open Auloud Scribe after installation, choose **Continue**, and click **Download voices**. Both Kokoro files must show **Verified** before you click **Play sample**.

## Optional NVIDIA rendering

CPU rendering is available with the standard install. On a compatible NVIDIA PC, open **Settings**, review **Read the NVIDIA CUDA license**, check **I accept the NVIDIA CUDA license**, and click **Install GPU support**. The CUDA packages download about 1.73 GB and use about 2.7 GB after installation. Click **Restart helper** when prompted.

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

```text
cdbdeb7b57664a29cdefd33f9c4765a0a9cc3b94c90e1e85beab13e8153828b4  Auloud-Player-2.3.0-core.apk
89f49b3f07fc4bf5e28de5bf4a21da67e4610741528905a63a713bc351b9e8ff  Auloud-Player-2.3.0-full.apk
d1ab5aaee2e385aa9b2a057a8cc36deb28376b7e5e7299dfb9043fbe93a5e34a  Auloud-Scribe-4.1.0-x64-setup.exe
d2892987dbd247652832ca85f63a94785ef03c4986711bccb9460af255a55eed  Player-core-LICENSE.txt
da59fee52a3def22d543c7864b615f24f60f282a34008b837d14b263a4dae8ce  Player-core-NOTICE.txt
d9ace377b8b9540935a8b0c0c217d7e616fe296bbf076dec8d255bfc697bafb4  Player-full-LICENSE.txt
f6ce2db1719d2f609ca02f96e39792612e4e57110055e30f51e7f49a7575f116  Player-full-NOTICE.txt
e0eedba615d5cd1b986afb6c5b3a4b1ae33713e7e9dc74d19daec5e3221f9d2e  Scribe-LICENSE.txt
f1b749329161847a1dec3f9e93ebbc1598ff9dda4dab50c04c191c7b89ac5611  Scribe-licenses.zip
```

## Code signing policy

See the [Auloud code signing policy](https://github.com/Zyxavy/Auloud#code-signing-policy) for signing and privacy details.

## Source and licenses

- Website and guides: [https://zyxavy.github.io/Auloud/](https://zyxavy.github.io/Auloud/)
- Source: tag `v4.1.0` (commit `ca1c8d0e7be85bee3d88e714ef2ed3edcf4ecad2`)
- Licenses and notices: `Scribe-licenses.zip`, `Scribe-LICENSE.txt`, `Player-core-LICENSE.txt`, `Player-core-NOTICE.txt`, `Player-full-LICENSE.txt`, and `Player-full-NOTICE.txt` attached to this release.
