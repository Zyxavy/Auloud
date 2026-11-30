# V4 Installer: one Windows installer, first-run setup, GPU opt-in

Status: approved plan (owner, 2026-11-30), not started. Decision: D-225. Contract: `docs/api.md` section 9.2. Depends on: `docs/plans/V4-TauriShell.md` (the installer packages the Tauri app; IN1 to IN5 can start after TS1c, IN6 needs TS12). Run with `/tiered-build docs/plans/V4-Installer.md`.

**Goal:** a non-technical user downloads one installer from GitHub Releases, installs without admin rights, gets the Kokoro models on first run, and can opt in to GPU rendering later, with no Python, uv, ffmpeg or espeak-ng setup.

**Why (read before any task):** setup is the biggest barrier to the public launch. Most of the packaging already exists: `scribe/dev/package_helper.py` builds a standalone helper (Python, Scribe, ffmpeg, espeak-ng inside `espeakng_loader`) in `cpu` and `gpu` variants (D-187), and `models.rs` already downloads the models with pinned sha256. This plan wraps them, it does not rebuild them.

**Architecture:**
- The installer is Tauri's NSIS bundler output for `scribe-rs/scribe-app`, per-user (`currentUser`), with the CPU helper bundle as resources and WebView2 through the bootstrapper.
- GPU is not in the installer. A `gpu-setup` helper job installs the pinned CUDA 12 stack into an overlay folder (`%LOCALAPPDATA%\Auloud\gpu-overlay`); the shell adds it to the helper's import path on the next start (api.md 9.2).
- Data rules on uninstall: always remove the app files and the GPU overlay (runtime, not user data). Only when the user ticks "delete app data": also remove the settings folder (`%APPDATA%\Auloud`) and logs. Never remove the workspace (books, renders, `<workspace>/models`): it is a folder the user chose and may hold their own files; the uninstaller shows its path instead.

## Global constraints (every task)

- No new dependency beyond D-227. Inno Setup is allowed only through IN2's fallback rule, and then needs an owner yes.
- Never write outside the install folder, `%APPDATA%\Auloud`, `%LOCALAPPDATA%\Auloud` and the workspace.
- Hash-pin every download (models: existing pins; GPU: lock hashes). A download with no hash is a bug.
- No em-dashes and no arrow characters. One commit per task, `INn: short summary`, no attribution lines. Stage only your files.
- Publishing a release, pushing tags and applying to SignPath are owner actions. Agents prepare files and checklists only.
- Test commands: as in `V4-TauriShell.md`; Python UI tests need `uv run --extra ui pytest ... -rs` with 0 skipped.

---

## IN0: Pin installer facts (routine, Haiku; no code)

**Why:** the uninstall data rules and the per-user mode depend on exact bundler behavior; guessing risks deleting the wrong folder.

**Steps:** from the Tauri 2 docs (Context7 or tauri.app), record with URLs in "Pinned facts" below: the `bundle.windows.nsis` keys for `installMode` and `webviewInstallMode`; how `bundle.resources` copies a directory and where it lands at runtime (`resource_dir`); what the built-in "delete app data" checkbox removes (expected: folders named after the bundle identifier, not ours); the NSIS hook mechanism (`installerHooks`, macro names such as `NSIS_HOOK_POSTUNINSTALL`) and the variable that holds the checkbox state; and whether python-build-standalone `install_only` builds include `pip` (if not, `python -m ensurepip` at packaging time).

**Done when:** every row has a value and a URL.

## IN1: Ship the GPU requirements file with the helper bundle (routine, Haiku)

**Why:** the `gpu-setup` job (IN5) installs exactly the locked CUDA stack; the hashes must come from `uv.lock` at packaging time, never from a live index.

**Files:** Modify `scribe/dev/package_helper.py` (write `gpu-requirements.txt` into the bundle root for the `cpu` variant: the `GPU_PACKAGES` lines with hashes from `export_requirements`, plus the `--extra-index-url` line for `ORT_CUDA_FEED`); modify `scribe/tests/test_package_helper.py`; record the file in `helper-manifest.json`.

**Must not change:** the `gpu` variant output; the existing pins; the CPU bundle's installed package set (`assert_variant_install`).

**Steps (test-first):** a test that feeds a small exported requirements text and asserts the GPU file holds exactly the five `GPU_PACKAGES` with their hashes and the feed URL, and nothing else.

**Done when:** `uv run pytest tests/test_package_helper.py -q` passes.

## IN2: NSIS bundle with the helper as resources (routine, Haiku; owner runs the build if it exceeds the agent's time)

**Why:** proves the bundler can carry about 12,000 files and 500 MB before anything depends on it.

**Files:** Modify `scribe-rs/scribe-app/src-tauri/tauri.conf.json` (`bundle.targets: ["nsis"]`, `bundle.resources` mapping the staged helper folder to `helper/`, `bundle.windows.nsis.installMode: "currentUser"`, WebView2 bootstrapper, Start-menu and desktop shortcuts, license file, version from `package.json`); create `scribe-rs/scribe-app/scripts/stage-helper.ps1` (runs `uv run python dev/package_helper.py --variant cpu --out <scribe-app>/src-tauri/resources/helper` from `scribe/`; the folder is gitignored).

**Steps:** stage the helper, run `npm run tauri build`, record in `docs/test-log.md`: installer size, build time, install time, installed file count.

**Fallback rule:** if the build fails because of the resources, or installing takes over 5 minutes on the dev machine, stop and report. The owner then decides whether to switch to Inno Setup 7 (D-225 item 1), which becomes task IN2b.

**Done when:** the installer installs per-user without a UAC prompt and the app starts and finds the helper (owner check on the dev machine).

## IN3: Find the bundled helper (routine, Haiku)

**Why:** the packaged app must start the helper from its resources without any user setting.

**Files:** Modify `scribe-rs/scribe-host/src/helper.rs` (helper resolution order: explicit settings path, then `<resource_dir>/helper`, then the existing fallbacks); the resource dir is passed in by `scribe-app` (no Tauri types inside `scribe-host`).

**Must not change:** the existing resolution tests (`resolve_command` tests in helper.rs keep passing); the dev-tree fallback.

**Steps (test-first):** add resolution tests with temp folders for: resource helper present and chosen; settings path wins over resources; nothing found gives the existing "no helper found" reason.

**Done when:** `cargo test -p scribe-host` and clippy pass.

## IN4: Uninstall data rules (HIGH-RISK, Sonnet)

**Why:** deleting the wrong folder destroys a user's books; keeping a 2.7 GB overlay wastes their disk.

**Files:** Create `scribe-rs/scribe-app/src-tauri/windows/hooks.nsh` (the hook from IN0), modify `tauri.conf.json` to include it.

**Rules:** always delete `%LOCALAPPDATA%\Auloud\gpu-overlay` and `%LOCALAPPDATA%\Auloud\gpu-overlay.partial`. Only when the delete-app-data checkbox is ticked: delete `%APPDATA%\Auloud` and `%LOCALAPPDATA%\Auloud\logs`. Never delete the workspace or anything under it, whatever the checkbox says; show its path from the settings file in the uninstall finish text if the hook can read it, otherwise show "Your books folder was kept".

**Steps:** write the hook with every path built from the two environment roots and a fixed subfolder name (no variables from settings in a delete command). Review: Sonnet at high effort reads every `RMDir` and `Delete` line against these rules.

**Done when:** the owner runs install, creates a workspace with one book, uninstalls twice (box unticked, then reinstall and box ticked) and records which folders remain in `docs/test-log.md`.

## IN5: `gpu-setup` job and `/api/gpu` routes in the helper (HIGH-RISK, Sonnet)

**Why:** GPU rendering is the speed path (D-185). It downloads 2.7 GB of NVIDIA wheels and changes what the helper imports, so a mistake breaks rendering or installs the wrong CUDA build (D-176).

**Files:** Modify `scribe/ui/jobs.py` (new kind `GPU_SETUP_KIND = "gpu-setup"`, no book lock, global FIFO, cancel deletes `<dir>.partial`, pause is `409 bad-state`), `scribe/ui/app.py` (routes from api.md 9.2), `scribe/cli.py` (`helper --gpu-overlay DIR`); create `scribe/gpu_overlay.py` (manifest read and validate, overlay status, the pip command line builder); create `scribe/tests/test_gpu_overlay.py` and `scribe/tests/test_ui_gpu.py`; move api.md 9.2 into sections 4 and 7.

**Must not change:** existing job kinds and their behavior; the helper's own `site-packages`; `--device auto` falling back to CPU when CUDA fails (D-177).

**Steps (test-first):**
1. Unit tests for `gpu_overlay.py`: manifest valid, missing, version mismatch (`broken`); the pip argv (`--require-hashes`, `--no-deps`, `--only-binary :all:`, `--target <dir>.partial`, the requirements path); detection with `nvidia-smi` present, absent and unreadable (reuse `check_gpu` logic from `cli.py`, do not copy it: move the shared part into `gpu_overlay.py` and call it from both).
2. Route tests with an injected fake runner (no network, no real pip): 400 without `accept_license`, 409 when not detected, 409 when running twice, success writes the manifest and renames the partial folder, failure leaves no overlay, cancel removes the partial folder, `DELETE` 409 while a job runs.
3. Implement.

**Done when:** `uv run --extra ui pytest tests/test_gpu_overlay.py tests/test_ui_gpu.py tests/test_ui_jobs.py -q -rs` passes with 0 skipped, and `uv run pytest -q` is green.

## IN6: GPU opt-in in the shell and the UI (routine, Haiku)

**Why:** the user needs one clear button, the NVIDIA license before download, honest progress, and a restart that picks up the overlay.

**Files:** Modify `scribe-rs/scribe-host/src/helper.rs` (always pass `--gpu-overlay`; set `PYTHONPATH=<overlay>/site-packages` only when `overlay-manifest.json` exists and parses), `scribe-rs/scribe-app/src/screens/Settings.svelte` and the wizard (a GPU panel from `GET /api/gpu`: detected name, license link and checkbox, install with job progress, "Restart helper" after `gpu_done`, "Remove GPU support"); tests in `scribe-host` (env and args with and without a valid manifest) and a Playwright spec with fixtures for each overlay state.

**Done when:** `cargo test -p scribe-host`, `npm test`, `npx playwright test tests/gpu.spec.ts` pass. Owner check: on the dev laptop (NVIDIA), install GPU support, restart, render a chapter, and confirm the job reports the CUDA device.

## IN7: Release checklist and GitHub Release (routine, Haiku prepares; owner publishes)

**Why:** a repeatable release; the owner should never have to remember the steps.

**Files:** Create `docs/release.md`: version bump points (`package.json`, `tauri.conf.json`, `scribe/pyproject.toml`); `cargo deny check` and an npm license listing; build the installer (IN2) and the Player APKs (`gradlew.bat :app:assembleCoreRelease :app:assembleFullRelease`, signed per `docs/ReleaseSigning.md`); write SHA-256 sums; release notes template with the SmartScreen note ("Windows may warn that the publisher is unknown: choose More info, then Run anyway; signing is in progress"), the GPU opt-in note, and the license files.

**Done when:** the owner follows `docs/release.md` once end to end and fixes any step that was wrong.

## IN8: SignPath Foundation application pack (routine, Haiku prepares; owner applies)

**Why:** free code signing removes the "unknown publisher" warning over time; their terms need a code signing policy page, a privacy note, an uninstaller and builds from their pipeline.

**Files:** Add a "Code signing policy" section and a short privacy statement ("no telemetry; network use only for model and GPU downloads and the LAN tablet send") to `README.md`; create `docs/signpath.md` listing their requirements with links and how Auloud meets each (license per component: Player core Apache-2.0, full GPL-3.0, Scribe AGPL-3.0; ask SignPath whether per-flavor licensing counts as dual licensing under their terms). A GitHub Actions signing workflow is a later task, written only if they accept.

**Done when:** the owner has submitted the application or decided not to.

## Owner checks

- Clean-machine install: Windows 11 Home has no Windows Sandbox, so use a VM or a second PC with no Python on PATH.
- SmartScreen behavior of the unsigned installer.
- GPU opt-in on the NVIDIA laptop (IN6).
- Uninstall folder rules (IN4).

## Pinned facts (IN0 fills this)

| Fact | Value | Source URL |
|---|---|---|
| `nsis.installMode` value for per-user | | |
| `webviewInstallMode` default and options | | |
| `bundle.resources` directory copy and runtime path | | |
| What the delete-app-data checkbox removes | | |
| NSIS hook macro names and checkbox variable | | |
| pip inside python-build-standalone `install_only` | | |
