# Auloud

Auloud turns ebooks into multi-voice audiobooks and plays them on an Android tablet with the text highlighted as it is read.

Auloud has two programs:

- Scribe runs on a PC. It reads a book, assigns a voice to each speaker and renders the audiobook bundle.
- Player runs on Android. It plays bundles with read-along text. It can also make audio on the tablet with on-device voices, or read a book aloud live before any audio exists.

Scribe and Player share one bundle format, defined in [docs/03-BundleSpec.md](docs/03-BundleSpec.md).

## What is in this repo

| Folder | Contents |
| --- | --- |
| [scribe/](scribe/) | Python CLI and library for drafting, rendering, validating and exporting bundles. |
| [scribe-rs/](scribe-rs/) | Rust workspace: the Scribe desktop app (`scribe-app`, Tauri), the API client and the render orchestrator. |
| [player/](player/) | Android app (Kotlin, Jetpack Compose, Media3, Room). |
| [spec/](spec/) | The bundle spec and shared test fixtures. |
| [parity/](parity/) | Harness that compares Python and Rust behavior. |
| [tools/ui-check/](tools/ui-check/) | Script that reads the tablet screen as text for UI checks. |
| [docs/](docs/) | Product, design, roadmap, test plan, decisions and runbooks. |

## Scribe quick start

1. Install the Scribe dependencies on Windows 11:
   - Python 3.11 or newer
   - `uv`
   - `ffmpeg` and `ffprobe` on `PATH`
   - `espeak-ng` 1.52.0
   - Kokoro model files `kokoro-v1.0.onnx` and `voices-v1.0.bin`
2. Check the setup, draft a book, build it and validate the bundle:

```powershell
cd scribe
uv sync
uv run scribe doctor
uv run scribe draft ..\MyBook.epub
uv run scribe build ..\MyBook.epub
uv run scribe validate bundles\<book-id>
```

3. Send the bundle to the tablet. In Player, open Settings, then "Receive books from your computer", and send the bundle to the address and code it shows. You can also copy the bundle folder into Player's books folder and tap Rescan.

### Scribe desktop app

The current desktop app is `scribe-app`, a Tauri app in `scribe-rs/` that starts the Python helper and talks to it over a local API. After setting up the source dependencies in the runbook, launch it with:

```powershell
cd scribe-rs/scribe-app
npm.cmd run tauri dev
```

[The current runbook](docs/ui-runbook.md) covers first-run setup and troubleshooting. For the shipped v3.0.0 portable release, see the [archived egui runbook](docs/archive/v3/ui-runbook.md).

`uv run scribe ui` serves a browser UI. It is a development test page, not the product app.

### Running Scribe from source

`uv run scribe` runs the copy of Scribe installed in `scribe/.venv`, which is a non-editable install. After you change files under `scribe/`, that copy is out of date until you refresh it. Run the source tree directly, or refresh the installed copy:

```powershell
cd scribe
uv run --no-sync python cli.py build ..\MyBook.epub
uv pip install --python .venv\Scripts\python.exe --reinstall-package auloud-scribe .
```

The first command runs the source tree. The second refreshes the installed copy. Use `--no-sync` with the first command. Avoid `uv sync --reinstall-package auloud-scribe` in this venv, because it also removes installed packages that are not in `uv.lock`.

## Scribe CLI

| Command | Key flags | What it does |
| --- | --- | --- |
| `doctor` | `--models-dir` | Checks Python, ffmpeg and ffprobe, espeak-ng, the TTS engine, model files and dependencies. |
| `draft` | `--work-dir` | Parses a book and writes the work folder with the script, cast and report files. |
| `build` | `--work-dir`, `--out-dir`, `--models-dir`, `--strict`, `--no-progress`, `--engine`, `--chapters`, `--pages`, `--device`, `--render-speed`, `--codec`, `--omit-source`, `--plan`, `--events-jsonl`, `--stop-file`, `--force-chapters` | Renders chapters and writes the audiobook bundle. |
| `inspect` | `--speakers` | Prints a bundle's chapters, speakers and sample sentences. |
| `validate` | none | Checks a bundle against the spec. |
| `voices` | `--sample`, `--out-dir`, `--models-dir`, `--speed`, `--voice`, `--engine` | Lists TTS voices or plays samples of them. |
| `ui` | `--port`, `--workspace`, `--no-browser` | Starts the browser test page. |
| `version` | none | Prints the Scribe version. |
| `cache stats` | `--work-dir` | Counts loose and packed sentences, cache bytes, and locked books. |
| `cache prune` | `--work-dir`, `--max-gb`, `--older-than-days`, `--dry-run` | Removes the oldest eligible sentences across books. |
| Global | `--help`, `--install-completion`, `--show-completion` | Shows help or installs shell completion. |

### Make a smaller bundle

Check that your Player supports bundle **1.3** before using either option below. Older Players may reject 1.3 even if they read 2.0. For compatibility, keep the default 64 kbps MP3 and the original book.

From `scribe/`, use FFmpeg with `libopus` to export 32 kbps mono Ogg Opus.

```powershell
uv run scribe build ..\MyBook.epub --codec opus
```

Add `--omit-source` to leave the original EPUB or PDF out of an Opus or MP3 bundle. You still need the book to build. Player keeps synchronized text and playback, but loses source verification and Original views. Keep your original file on the PC.

Both options preserve named voices and chapter ranges. See the [codec comparison and device checks](docs/perf/scribe-p15.md) for limitations.

### Free space in the speech cache

Run these commands from `scribe/`. If you built with a custom workspace, pass the same `--work-dir` to both commands. The default is `.scribe`.

```powershell
uv run scribe cache stats
uv run scribe cache prune --max-gb 5 --older-than-days 30 --dry-run
```

Review the estimate before dropping `--dry-run`. This example targets 5 GiB and keeps entries from the last 30 days. **With only `--older-than-days 30`, Scribe removes every eligible entry older than 30 days.** Pruning skips locked books and leaves rendered chapters and published bundles intact. Future builds may need to synthesize deleted sentences again.

Keep the default 24-bit FLAC for speech checks. The experimental 16-bit cache can miss clipping near the detection threshold. See [Scribe cache storage](docs/perf/scribe-p12.md) for the comparison and workspace limits.

### Common build flags

- `--out-dir`: where the bundle is written.
- `--models-dir`: the folder with the Kokoro model files.
- `--strict`: stop at the first chapter error.
- `--no-progress`: hide the progress bar.
- `--engine`: `auto` (the default), `rust` or `python`. Each build prints which engine it chose.
- `--chapters`: render only some chapters, for example `3-5,7`.
- `--pages`: render a page range from a PDF.
- `--device`: `auto`, `cpu` or `cuda`.
- `--render-speed`: `slow`, `balanced` or `fast`.
- `--plan`: show the work without rendering audio.
- `--force-chapters`: render the chosen chapters again even if they are cached.

### Engine choice (D-218, D-244)

The Windows installer includes the release orchestrator. In **Jobs**, each build shows the selected backend, worker count and threads per worker. If Rust fails to launch, the job switches to Python and shows the reason.

With the default `--engine auto` and `--device auto`, Scribe selects Rust when the orchestrator is available, ONNX Runtime reports CUDA support and `nvidia-smi` reports at least 5,800 MiB free. It uses two workers with four threads each. CPU, low memory, unknown memory and a missing orchestrator select Python. `--render-speed slow` keeps the serial Python render. The CLI accepts `--engine python`, `--engine rust`, `--workers` and `--worker-threads` for explicit control.

## Player

Player supports Android 7.0 (API 24) and newer. The test device is a Samsung Galaxy Tab A7 10.4 on Android 12.

What it does:

- Plays audiobook bundles with a chapter rail, 30 second skips, speed and a sleep timer.
- Shows the book text beside or under the player when "Read along" is on, and highlights the sentence being read.
- Opens EPUBs directly. A book without audio can be read aloud live with an Android voice, or turned into audio on the tablet with "Make audiobook".
- Receives bundles from Scribe over the local Wi-Fi network. It makes no other network connections.

Player has two build flavors. `core` uses Android voices and is Apache-2.0. `full` adds Piper and Kitten voice packs and is GPL-3.0.

### Add offline voices

In Full, open **Settings > Choose voices**. Choose **Download Balanced** for Piper Joe Medium (a deeper male US voice) or Piper Lessac Medium, each about 67 MB. **Download High** offers Kitten Nano FP32 (64 MB). Your browser downloads the pack from the upstream project. Return to Voices, tap **Install downloaded pack** and choose the original `.tar.bz2` file in Downloads. Leave it compressed. Player checks the file before installation. Select **Balanced** and choose **Joe** under **Narrator**. If both Piper packs are installed, you can choose Lessac separately for **Dialogue**. Use **Check device speed** for a tier recommendation.

You can also download [Balanced](https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-en_US-lessac-medium.tar.bz2) or [High](https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kitten-nano-en-v0_8-fp32.tar.bz2) on a computer and copy the file to Downloads. Each model has its own [terms](docs/perf/player-p3.md#model-provenance).

### Read a PDF

Open the book and choose **Read** to see the original pages, including pictures and columns. **Read from here** starts live speech at the first available sentence on the displayed page. **Follow audio** returns to the spoken page after browsing. Switch to **Text view** for sentence highlights or adjustable type. Speech depends on extractable text. Image-only scans need OCR first.

### Build Player

Build, test and install from `player/` on Windows:

```powershell
cd player
gradlew.bat :app:assembleCoreRelease :app:assembleFullRelease
gradlew.bat :app:testCoreDebugUnitTest :app:testFullDebugUnitTest --no-daemon
gradlew.bat :app:lintCoreDebug :app:lintFullDebug
adb install -r app\build\outputs\apk\core\debug\app-core-debug.apk
```

Launch the app from adb with the launcher intent. A plain `am start -n` stacks copies of the activity and breaks Back:

```powershell
adb shell am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n app.auloud.player/app.auloud.player.MainActivity
```

`tools/ui-check/ui_check.py` prints every element on the tablet screen with its label, position and size, and flags touch targets under 48 dp and buttons without a label. Give it a screen name from `tools/ui-check/screens.json` to check the words that screen must and must not show:

```powershell
uv run --no-project python tools/ui-check/ui_check.py library
```

## Use with agents

The Scribe pipeline is a short series of commands, so a coding agent can run it one step at a time:

```powershell
uv run scribe doctor
uv run scribe draft MyBook.epub
uv run scribe build MyBook.epub
uv run scribe validate bundles\<book-id>
```

Give the agent one step per run: check the setup, draft the book, build the bundle, then validate it. A failure then shows up at the step that caused it. [AGENTS.md](AGENTS.md) holds the rules agents follow in this repo.

## Docs

- [docs/01-PRD.md](docs/01-PRD.md) has the product goals.
- [docs/04-Roadmap.md](docs/04-Roadmap.md) has the current roadmap.
- [docs/05-ScribeDesign.md](docs/05-ScribeDesign.md) describes the Scribe architecture.
- [docs/06-PlayerDesign.md](docs/06-PlayerDesign.md) describes the Player architecture and screens.
- [DESIGN.md](DESIGN.md) is the visual design system.
- [docs/ui-runbook.md](docs/ui-runbook.md) covers setup and troubleshooting for the Scribe app and the Player UI checks.
- [docs/08-Licenses.md](docs/08-Licenses.md) lists licenses and model attribution.
- [docs/DECISIONS.md](docs/DECISIONS.md) records design decisions.
- The [archived v2 contributor guide](docs/archive/v2/explainer/00-start-here.md) explains how Scribe and Player worked in v2.

## Books and copyright

Process only books you have the right to use. This repo contains code and public-domain or self-made test fixtures. It contains no copyrighted books and no audiobooks made from them.

## Code signing policy

Windows installers are unsigned during the rollout. We plan to use free code signing from [SignPath.io](https://signpath.io/) with a certificate from [SignPath Foundation](https://signpath.org/). The repository maintainer, [Zyxavy](https://github.com/Zyxavy), commits and reviews changes and approves each release signing request. The [release checklist](docs/release.md) describes how we build and verify the release.

### Privacy

Auloud collects no telemetry. Books, generated audio, and reading progress stay on your devices. Scribe connects to GitHub when you download the Kokoro models and to PyPI and Microsoft's Azure Artifacts when you opt in to GPU support. Sending a book over Wi-Fi transfers the bundle to the Player device you pair on your local network. [GitHub privacy statement](https://docs.github.com/en/site-policy/privacy-policies/github-general-privacy-statement) · [PyPI privacy notice](https://policies.python.org/pypi.org/Privacy-Notice/) · [Microsoft privacy statement](https://www.microsoft.com/en-us/privacy/privacystatement/)

Windows setup can download Microsoft Edge WebView2 if it is missing. WebView2 handles its own updates and diagnostic data. Microsoft Defender SmartScreen uses data to check the reputation of software and downloads. [WebView2 data and privacy](https://learn.microsoft.com/en-us/microsoft-edge/webview2/concepts/data-privacy)

## License

- Player `core`: Apache-2.0
- Player `full`: GPL-3.0
- Scribe: AGPL-3.0-or-later
- Voice models and packs can carry their own licenses. See [docs/08-Licenses.md](docs/08-Licenses.md).
