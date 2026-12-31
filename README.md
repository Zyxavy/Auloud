# Auloud

Turn your own EPUBs and PDFs into offline multi-voice audiobooks, then listen on Android with synchronized read-along text.

Auloud runs locally on your own devices with no account, no cloud TTS, and no telemetry.

- [Website, downloads, and guides](https://zyxavy.github.io/Auloud/)
- [Latest GitHub Release](https://github.com/Zyxavy/Auloud/releases/latest)
- [Bundle specification](docs/03-BundleSpec.md)

![Auloud Scribe desktop app showing the Cast screen with readable voices and audition controls](site/assets/img/scribe-cast.png)

![Auloud Player 2.3.0 running on an Android tablet reading Pride and Prejudice with live word highlighting and playback controls](site/assets/img/player-tablet-live.png)

## Two apps, one open format

- **Auloud Scribe (Windows 11 x64)** reads an EPUB or PDF, casts distinct voices for the narrator and dialogue characters, previews pacing and pronunciation, makes audio on CPU or an optional NVIDIA GPU, and sends finished books to your Android device over local Wi-Fi or USB.
- **Auloud Player (Android 7.0+)** plays multi-voice audiobooks with highlighted read-along text and speaker cues. It also opens EPUBs and PDFs directly on the device, reads them aloud live with on-device voices, or makes audio locally. It is tested down to older 1.5 GB RAM tablets.

Scribe and Player share one documented folder format in [docs/03-BundleSpec.md](docs/03-BundleSpec.md).

## Download

Get the latest Windows installer, Android APKs, and `SHA256SUMS.txt` from the [GitHub Releases page](https://github.com/Zyxavy/Auloud/releases/latest) or the [Auloud website](https://zyxavy.github.io/Auloud/downloads.html).

| Download | Platform | License | Best for |
| --- | --- | --- | --- |
| `Auloud-Scribe-<version>-x64-setup.exe` | Windows 11 x64 | AGPL-3.0-or-later | Making multi-voice audiobooks on a PC with Kokoro voices |
| `Auloud-Player-<version>-core.apk` | Android 7.0+ | Apache-2.0 | Smaller download using Android system voices, no GPL runtime |
| `Auloud-Player-<version>-full.apk` | Android 7.0+ | GPL-3.0 | Adds offline Piper (Lessac, Joe) and Kitten Nano FP32 neural voices |

### Windows setup

1. Compare the installer's SHA-256 hash against `SHA256SUMS.txt`.
2. Run the installer. Windows may warn that the publisher is unknown because builds are currently unsigned. Choose **More info**, then **Run anyway** if the hash matches.
3. Open Auloud Scribe, choose **Continue**, and click **Download voices** to fetch and verify the Kokoro voice files.
4. Click **Play sample**, then **Add book** to import an EPUB or PDF.
5. Optional NVIDIA GPU rendering is available in **Settings**. Read and accept the NVIDIA CUDA terms, click **Install GPU support** (downloads about 1.73 GB, uses about 2.7 GB installed), and click **Restart helper**.

### Android setup

1. Download either the **Core** or **Full** APK and compare its SHA-256 hash against `SHA256SUMS.txt`.
2. Open the APK in your Android file manager. Allow that file manager to install unknown apps when prompted, then install Auloud Player.
3. Turn the unknown-apps permission back off after installation.
4. For updates, install the new APK over the existing app to keep your library and reading progress.

### Send a book over local Wi-Fi

1. Connect your PC and Android device to the same local Wi-Fi network.
2. On Android, open **Receive books from your computer** (or **Settings**, then **Receive via Wi-Fi**).
3. In Scribe, open **Send to tablet** and click **Find tablet**, or enter the shown **Tablet address** and 6-digit **Pairing code**.
4. Click **Send over Wi-Fi**. You can also copy an audiobook folder over USB into the device's `/Auloud` watch folder.

### Add offline voices in Player Full

In Player Full, open **Settings**, then **Choose voices**. Choose **Download Balanced** for Piper Lessac Medium (67 MB), **Download Joe** for Piper Joe Medium (67 MB), or **Download High** for Kitten Nano FP32 (64 MB). Your browser downloads the `.tar.bz2` archive from the upstream model release. Return to **Choose voices**, tap **Install downloaded pack**, and pick the compressed `.tar.bz2` file in Downloads without extracting it. Player verifies the file before installation. Use **Check device speed** for a tier recommendation.

You can also download [Piper Lessac Medium](https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-en_US-lessac-medium.tar.bz2) or [Kitten Nano FP32](https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kitten-nano-en-v0_8-fp32.tar.bz2) on a PC and send the archive over Wi-Fi or copy it to Downloads. Each model keeps its own [terms](docs/perf/player-p3.md#model-provenance).

### Read a PDF in Player

Import a PDF with **Add book**, then **Import EPUB or PDF**. Open the book and choose **Read** to view the original pages with figures and columns. Use **Read from here** to start live speech on the visible page, **Search PDF** to search pages offline, and **Bookmark page** or **Save highlight** to save marks. Switch to **Text view** for sentence highlights and adjustable type. Speech requires extractable text; image-only scans need OCR first.

## Repository layout

| Folder | Contents |
| --- | --- |
| [scribe/](scribe/) | Python CLI and library for drafting, rendering, validating, and exporting bundles. |
| [scribe-rs/](scribe-rs/) | Rust workspace: the Scribe desktop app (`scribe-app`, Tauri 2 + Svelte 5), API client, host library, and render orchestrator. |
| [player/](player/) | Android app (Kotlin, Jetpack Compose, Media3, Room). |
| [site/](site/) | Static GitHub Pages website deployed by `.github/workflows/pages.yml`. |
| [spec/](spec/) | Bundle specification and shared test fixtures. |
| [parity/](parity/) | Harness that compares Python and Rust behavior. |
| [tools/ui-check/](tools/ui-check/) | Script that reads the Android screen as text for UI checks. |
| [docs/](docs/) | Product goals, design docs, roadmap, test plan, decisions, benchmarks, and runbooks. |

## Build from source

### Scribe CLI and Python library

1. Install dependencies on Windows 11:
   - Python 3.11 or newer
   - `uv`
   - `ffmpeg` and `ffprobe` on `PATH`
   - `espeak-ng` 1.52.0
   - Kokoro model files `kokoro-v1.0.onnx` and `voices-v1.0.bin`
2. Check the setup, draft a book, build it, and validate the bundle:

```powershell
cd scribe
uv sync
uv run scribe doctor
uv run scribe draft ..\MyBook.epub
uv run scribe build ..\MyBook.epub
uv run scribe validate bundles\<book-id>
```

### Scribe desktop app

The desktop app is `scribe-app` in `scribe-rs/scribe-app`. It launches the local Python helper and communicates over the localhost API in [docs/api.md](docs/api.md). After setting up source dependencies per [docs/ui-runbook.md](docs/ui-runbook.md), run:

```powershell
cd scribe-rs/scribe-app
npm.cmd run tauri dev
```

For the shipped v3.0.0 portable egui release, see the [archived egui runbook](docs/archive/v3/ui-runbook.md). `uv run scribe ui` serves a browser development page and is not the product desktop app.

### Running Scribe from source after edits

`uv run scribe` runs the copy installed in `scribe/.venv`, which is a non-editable install. After changing files under `scribe/`, run the source tree directly or refresh the installed copy:

```powershell
cd scribe
uv run --no-sync python cli.py build ..\MyBook.epub
uv pip install --python .venv\Scripts\python.exe --reinstall-package auloud-scribe .
```

Avoid `uv sync --reinstall-package auloud-scribe` in this venv because it removes installed packages not listed in `uv.lock`.

### Scribe CLI reference

| Command | Key flags | What it does |
| --- | --- | --- |
| `doctor` | `--models-dir` | Checks Python, ffmpeg and ffprobe, espeak-ng, the TTS engine, model files, and dependencies. |
| `draft` | `--work-dir` | Parses a book and writes the work folder with script, cast, and report files. |
| `build` | `--work-dir`, `--out-dir`, `--models-dir`, `--strict`, `--no-progress`, `--engine`, `--chapters`, `--pages`, `--device`, `--render-speed`, `--codec`, `--omit-source`, `--plan`, `--events-jsonl`, `--stop-file`, `--force-chapters` | Renders chapters and writes the audiobook bundle. |
| `inspect` | `--speakers` | Prints a bundle's chapters, speakers, and sample sentences. |
| `validate` | none | Checks a bundle against the spec. |
| `voices` | `--sample`, `--out-dir`, `--models-dir`, `--speed`, `--voice`, `--engine` | Lists TTS voices or plays samples of them. |
| `send` | `--host`, `--port`, `--code-stdin` | Sends a validated bundle to a listening Player over local Wi-Fi. |
| `ui` | `--port`, `--workspace`, `--no-browser` | Starts the browser development page. |
| `version` | none | Prints the Scribe version. |
| `cache stats` | `--work-dir` | Counts loose and packed sentences, cache bytes, and locked books. |
| `cache prune` | `--work-dir`, `--max-gb`, `--older-than-days`, `--dry-run` | Removes the oldest eligible sentences across books. |
| Global | `--help`, `--install-completion`, `--show-completion` | Shows help or installs shell completion. |

#### Make a smaller bundle

Confirm that your Player supports bundle **1.3** before using these options. For widest compatibility, keep the default 64 kbps CBR MP3 and the embedded original file.

From `scribe/`, encode 32 kbps mono Ogg Opus with FFmpeg `libopus`:

```powershell
uv run scribe build ..\MyBook.epub --codec opus
```

Add `--omit-source` to exclude the original EPUB or PDF from an Opus or MP3 bundle. Player keeps synchronized text and playback, while Original PDF and EPUB views require keeping the source file. See [docs/perf/scribe-p15.md](docs/perf/scribe-p15.md) for codec measurements and limits.

#### Free space in the speech cache

Run these commands from `scribe/`, passing the same `--work-dir` if you use a custom workspace (default `.scribe`):

```powershell
uv run scribe cache stats
uv run scribe cache prune --max-gb 5 --older-than-days 30 --dry-run
```

Review the estimate before removing `--dry-run`. Passing only `--older-than-days 30` removes every eligible entry older than 30 days. Pruning skips locked books and leaves rendered chapters and published bundles intact. Keep the default 24-bit FLAC speech cache for clipping detection; see [docs/perf/scribe-p12.md](docs/perf/scribe-p12.md).

#### Engine choice

The Windows installer bundles the release Rust orchestrator. In **Jobs**, each build shows the chosen backend, worker count, and threads per worker. If Rust fails to start, the job falls back to Python and records the reason.

With `--engine auto` and `--device auto`, Scribe selects Rust when the orchestrator is present, ONNX Runtime reports CUDA support, and `nvidia-smi` reports at least 5,800 MiB free (two workers, four threads each). CPU runs, low or unknown VRAM, and `--render-speed slow` select Python. Use `--engine python`, `--engine rust`, `--workers`, and `--worker-threads` for explicit control.

### Build Player from source

Build, test, and install from `player/` on Windows:

```powershell
cd player
gradlew.bat :app:assembleCoreRelease :app:assembleFullRelease
gradlew.bat :app:testCoreDebugUnitTest :app:testFullDebugUnitTest --no-daemon
gradlew.bat :app:lintCoreDebug :app:lintFullDebug
adb install -r app\build\outputs\apk\core\debug\app-core-debug.apk
```

Launch Player via `adb` with the launcher intent so Back navigation stays clean:

```powershell
adb shell am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n app.auloud.player/app.auloud.player.MainActivity
```

Run `tools/ui-check/ui_check.py` to inspect UI labels, positions, and 48 dp touch targets on a connected device:

```powershell
uv run --no-project python tools/ui-check/ui_check.py library
```

## Use with agents

Scribe exposes a structured CLI and JSON contract ([docs/cli-agent-contract.md](docs/cli-agent-contract.md)) so coding agents can run one step at a time:

```powershell
uv run scribe doctor
uv run scribe draft MyBook.epub
uv run scribe build MyBook.epub
uv run scribe validate bundles\<book-id>
```

Repository rules for agents live in [AGENTS.md](AGENTS.md) and [docs/agent-workflow.md](docs/agent-workflow.md).

## Documentation

- [docs/01-PRD.md](docs/01-PRD.md) product goals
- [docs/04-Roadmap.md](docs/04-Roadmap.md) current roadmap
- [docs/05-ScribeDesign.md](docs/05-ScribeDesign.md) Scribe architecture
- [docs/06-PlayerDesign.md](docs/06-PlayerDesign.md) Player architecture and screens
- [DESIGN.md](DESIGN.md) visual design system (Direction A, On Air)
- [docs/ui-runbook.md](docs/ui-runbook.md) setup, troubleshooting, and UI checks
- [docs/release.md](docs/release.md) release build and verification checklist
- [docs/08-Licenses.md](docs/08-Licenses.md) third-party licenses and voice model provenance
- [docs/DECISIONS.md](docs/DECISIONS.md) architectural decision log

## Books and copyright

Process only books you have the right to use. This repository contains code and public-domain or self-made test fixtures. It contains no copyrighted books and no audiobooks made from them.

## Code signing policy

Windows installers are unsigned during the rollout. We plan to use free code signing from [SignPath.io](https://signpath.io/) with a certificate from [SignPath Foundation](https://signpath.org/). The repository maintainer, [Zyxavy](https://github.com/Zyxavy), commits and reviews changes and approves each release signing request. The [release checklist](docs/release.md) describes how we build and verify each release.

### Privacy

Auloud collects no telemetry. Books, generated audio, and reading progress stay on your devices. Scribe connects to GitHub when you download the Kokoro models and to PyPI and Microsoft's Azure Artifacts when you opt in to GPU support. Sending a book over Wi-Fi transfers the bundle to the Player device you pair on your local network. [GitHub privacy statement](https://docs.github.com/en/site-policy/privacy-policies/github-general-privacy-statement) · [PyPI privacy notice](https://policies.python.org/pypi.org/Privacy-Notice/) · [Microsoft privacy statement](https://www.microsoft.com/en-us/privacy/privacystatement/)

Windows setup can download Microsoft Edge WebView2 if it is missing. WebView2 handles its own updates and diagnostic data. Microsoft Defender SmartScreen uses data to check the reputation of software and downloads. [WebView2 data and privacy](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/data-privacy)

## License

- Player `core`: Apache-2.0
- Player `full`: GPL-3.0
- Scribe: AGPL-3.0-or-later
- Voice models and packs carry their own licenses. See [docs/08-Licenses.md](docs/08-Licenses.md).
