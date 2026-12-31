# Auloud v4.1.1: Player 2.3.1 for Android and Scribe 4.1.0 for Windows

## Downloads

- Auloud Player 2.3.1 core APK (`Auloud-Player-2.3.1-core.apk`, 6.7 MB)
- Auloud Player 2.3.1 full APK with Piper and Kitten voices (`Auloud-Player-2.3.1-full.apk`, 58.7 MB)
- Auloud Scribe 4.1.0 for Windows 11 x64 (`Auloud-Scribe-4.1.0-x64-setup.exe`, 191.5 MB, unchanged from `v4.1.0`)
- `SHA256SUMS.txt`, `Scribe-licenses.zip`, and component license and notice files

## Android setup

Download one APK. Choose **Core** for Android system voices (Apache-2.0, smaller download) or **Full** for offline Piper and Kitten neural voices (GPL-3.0). Compare its SHA-256 hash with `SHA256SUMS.txt`. Open the APK in Files. If Android prompts you, allow this file manager to install unknown apps, then choose **Install**. Turn that permission off again after installation.

Player 2.3.1 (`versionCode 13`) is signed with the same release certificate as 2.3.0 (`CN=Auloud Player, O=Auloud`, SHA-256 `361b717ea399749492f37d910fd76dab2185843b342c8948b055b4302e00d017`). Install over Player 2.3.0 to keep your library and reading history. If you are upgrading from `v4.0.0`, uninstall the older APK first because `v4.0.0` used a local test key.

## Windows setup

`Auloud-Scribe-4.1.0-x64-setup.exe` is identical to `v4.1.0`. If you already installed Scribe 4.1.0, you do not need to reinstall it.

Compare `Auloud-Scribe-4.1.0-x64-setup.exe` against `SHA256SUMS.txt`. Windows may warn that the publisher is unknown because builds are currently unsigned. If the SHA-256 hash matches and you trust this release, choose **More info**, then **Run anyway**.

## Changes since v4.1.0

### Auloud Player 2.3.1 (Android)

- Bumped Android Player package version to `2.3.1` (`versionCode 13`) across Core and Full builds.
- Unified chapter and PDF speech preparation, cancellation, generation validation, player attachment, and driver cleanup so failed transitions cannot crash `PlaybackService` or leave `MediaSession` attached to a released player.
- Added book-aware paused fallback so switching books before a failed chapter transition cannot reattach another book's media or overwrite progress.
- Retired superseded silent-pause entries in `StreamCore` and added a speed-aware System TTS watchdog that releases the speech wake lock, preserves the resume sentence, and exposes manual retry (including in PDF previews).
- Completed inter-chapter wake-lock handoff immediately after playback starts so pausing or losing focus before the first callback releases both wake locks promptly.
- Classified neural synthesis `OutOfMemoryError` and `UnsatisfiedLinkError` failures into a bounded manual-retry path instead of triggering repeated automatic reloads.
- Preserved book-scoped render-pause ownership across same-book chapter handoffs (D-134).

### Auloud Scribe 4.1.0 (Windows desktop and CLI)

- Unchanged from `v4.1.0` (`Auloud-Scribe-4.1.0-x64-setup.exe` carried over so the latest release and download page provide the complete desktop and Android set).

## SHA-256 checksums

```text
ce8480d0942c062930b2c1b6e855d9307bb431907b0c6663528f50ea8c6261d2  Auloud-Player-2.3.1-core.apk
ee57976ab9383cd3c451d9062c6945f1ac19e14a988d4c73d1d2865c61209b20  Auloud-Player-2.3.1-full.apk
d1ab5aaee2e385aa9b2a057a8cc36deb28376b7e5e7299dfb9043fbe93a5e34a  Auloud-Scribe-4.1.0-x64-setup.exe
d2892987dbd247652832ca85f63a94785ef03c4986711bccb9460af255a55eed  Player-core-LICENSE.txt
da59fee52a3def22d543c7864b615f24f60f282a34008b837d14b263a4dae8ce  Player-core-NOTICE.txt
d9ace377b8b9540935a8b0c0c217d7e616fe296bbf076dec8d255bfc697bafb4  Player-full-LICENSE.txt
f6ce2db1719d2f609ca02f96e39792612e4e57110055e30f51e7f49a7575f116  Player-full-NOTICE.txt
e0eedba615d5cd1b986afb6c5b3a4b1ae33713e7e9dc74d19daec5e3221f9d2e  Scribe-LICENSE.txt
e8f53f2486146f04c6189723ddcfd5ab6eab4adc158390fae1b69e0b09cc4b8f  Scribe-licenses.zip
```

## Code signing policy

See the [Auloud code signing policy](https://github.com/Zyxavy/Auloud#code-signing-policy) for signing and privacy details.

## Source and licenses

- Website and guides: [https://zyxavy.github.io/Auloud/](https://zyxavy.github.io/Auloud/)
- Source: tag `v4.1.1` (commit `7ed05331330113013a9bad2c4fa9039b7fd0bf48`)
- Licenses and notices: `Scribe-licenses.zip`, `Scribe-LICENSE.txt`, `Player-core-LICENSE.txt`, `Player-core-NOTICE.txt`, `Player-full-LICENSE.txt`, and `Player-full-NOTICE.txt` attached to this release.
