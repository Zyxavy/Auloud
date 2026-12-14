# V4 Installer: one Windows installer, first-run setup, GPU opt-in

Status: approved plan (owner, 2026-11-30). IN0 and IN1 complete. IN2's installer build passed and clean-machine and first-launch checks are pending. IN3 and IN4 are complete. Both uninstall runs passed on the development PC. IN5 and IN6 passed their automated checks and the RTX 4050 CUDA render. IN7's checklist is in [release.md](../release.md). Release signing, the final owner walkthrough, and publication are pending. Decision: D-225. Contract: `docs/api.md` sections 4 and 7. Depends on: `docs/plans/V4-TauriShell.md`. Run with `/tiered-build docs/plans/V4-Installer.md`.

**Goal:** a non-technical user downloads one installer from GitHub Releases, installs without admin rights, gets the Kokoro models on first run, and can opt in to GPU rendering later, with no Python, uv, ffmpeg or espeak-ng setup.

After both model files verify, **Play test sample** in first-run setup generates and plays a Kokoro sample. On a clean Windows machine, play that sample, open **Add book**, and send a rendered test book to Player over Wi-Fi. Save a position and a mark, resend an updated render of the same book, and verify both are still available. Sending the same files again should report **Already on tablet**.

**Why (read before any task):** setup is the biggest barrier to the public launch. Most of the packaging already exists. `scribe/dev/package_helper.py` builds a standalone helper (Python, Scribe, ffmpeg, espeak-ng inside `espeakng_loader`) in `cpu` and `gpu` variants (D-187), and `models.rs` already downloads the models with pinned sha256. This plan wraps these two pieces and does not rebuild them.

**Architecture:**
- The installer is Tauri's NSIS bundler output for `scribe-rs/scribe-app`. It installs per-user (`currentUser`), carries the CPU helper bundle as resources, and installs WebView2 through the bootstrapper.
- GPU is not in the installer. A `gpu-setup` helper job installs the pinned CUDA 12 stack into an overlay folder (`%LOCALAPPDATA%\Auloud\gpu-overlay`). The shell adds the overlay folder to the helper's import path on the next start (`docs/api.md` section 7).
- On uninstall, remove the app files and the GPU overlay after the workspace safety checks. Remove the settings folder (`%APPDATA%\Auloud`) and logs only when the user ticks "delete app data". Keep the workspace, including books, renders, and `<workspace>/models`, and show its path when available.

## Global constraints (every task)

- No new dependency beyond D-227. Inno Setup is allowed only through IN2's fallback rule, and then needs an owner yes.
- Store Auloud files in the install folder, `%APPDATA%\Auloud`, `%LOCALAPPDATA%\Auloud` or the workspace. NSIS uses the standard Windows shortcut and registry locations and stages the WebView2 bootstrapper in Windows temporary storage.
- Hash-pin downloads. Models use the existing pins, and GPU packages use the lock hashes. The only exception is Microsoft's Evergreen WebView2 bootstrapper and its runtime download during Windows setup (D-225).
- No em-dashes and no arrow characters. One commit per task, `INn: short summary`, with no attribution lines. Stage only your files.
- Publishing a release, pushing tags and applying to SignPath are owner actions. Agents prepare files and checklists only.
- Test commands are the same as in `V4-TauriShell.md`. Python UI tests need `uv run --extra ui pytest ... -rs` with 0 skipped.

---

## IN0: Pin installer facts (routine, Haiku; no code)

**Why:** the uninstall data rules and the per-user mode depend on exact bundler behavior. A guess can delete the wrong folder.

**Steps:** from the Tauri 2 docs (Context7 or tauri.app), record these facts with URLs in "Pinned facts" below:
- the `bundle.windows` settings for `nsis.installMode` and `webviewInstallMode`;
- how `bundle.resources` copies a directory and where it lands at runtime (`resource_dir`);
- what the built-in "delete app data" checkbox removes (expected: folders named after the bundle identifier, not our folders);
- the NSIS hook mechanism (`installerHooks`, macro names such as `NSIS_HOOK_POSTUNINSTALL`) and the variable that holds the checkbox state;
- whether python-build-standalone `install_only` builds include `pip`. If they do not, packaging runs `python -m ensurepip`.

**Done when:** every row has a value and a URL.

## IN1: Ship the GPU requirements file with the helper bundle (routine, Haiku)

**Why:** the `gpu-setup` job (IN5) installs exactly the locked CUDA stack. The hashes must come from `uv.lock` at packaging time, never from a live index.

**Files:** Modify `scribe/dev/package_helper.py`. For the `cpu` variant, it writes `gpu-requirements.txt` into the bundle root with the `GPU_PACKAGES` lines and their hashes from `export_requirements`, plus the `--extra-index-url` line for `ORT_CUDA_FEED`. Modify `scribe/tests/test_package_helper.py`. Record the file in `helper-manifest.json`.

**Must not change:** the `gpu` variant output; the existing pins; the CPU bundle's installed package set (`assert_variant_install`).

**Steps (test-first):** write a test that feeds a small exported requirements text. It asserts that the GPU file holds exactly the five `GPU_PACKAGES` with their hashes and the feed URL, and nothing else.

**Done when:** `uv run pytest tests/test_package_helper.py -q` passes.

## WP2 desktop rendering

On 2026-12-14 the release Tauri app ran from a temporary directory outside the checkout on the development PC. WebView2 automation drove Make audio and Jobs. The app inherited a Windows-only PATH and no Python or orchestrator override. The CPU helper used the five pinned CUDA packages from the local wheel cache in an isolated GPU overlay. The desktop host supplied the overlay and bundled ffmpeg paths.

The manifest and running executable identified release 0.1.0, SHA-256 `87a6217c1be52d172249e36b5e02f107d03e8fc18674bec8f62feb76af76832f`. Both workers reported CUDA on the RTX 4050. The fixture was a synthetic 221-chapter EPUB with repeated sentences. These are functional checks. Repetition allows cache hits even on the cold run.

| Native Jobs check | Observed result |
| --- | --- |
| Cold range 201-220 | Rust selected two workers with four threads each. Synthesis reached 520/520. The final counts were 30 rendered and 490 cached. Peak sampled GPU memory was 5,349 MiB. |
| Same range warm | All 20 chapters skipped. No synthesis events. Peak sampled GPU memory was 686 MiB. |
| Retry after invalidating only chapter 207's private digest | Pause reached the paused state. Holding the test executable open for writing during Resume forced Windows error 32. Jobs showed the error and Python with four workers and one thread each. The retry reused 26 cached sentences, rendered zero new sentences and skipped 19 chapters. |
| Export integrity | Both exports passed `scribe validate`. All MP3 and chapter JSON bytes matched. Both manifests and the private render folder contained only the requested source chapters. |

GPU memory is device-wide `nvidia-smi` memory used, sampled about every 0.6 seconds during each job. A shorter spike could go unobserved.

**Open Windows check.** On a clean Windows machine with an eligible NVIDIA GPU, install the NSIS build and follow the [release checks](../release.md#check-a-clean-windows-install). Enable GPU support and restart the helper. With at least 5,800 MiB free, run the cold and warm range in Make audio. Record the Jobs diagnostics, executable path and hash, sampled VRAM, progress and source indices. Validate the export before and after Pause and Resume.

## IN2: NSIS bundle with the helper as resources (routine, Haiku; owner runs the build if it exceeds the agent's time)

**Why:** this task proves that the bundler can carry about 12,000 files and 500 MB before anything depends on it.

**Files:** Modify `scribe-rs/scribe-app/src-tauri/tauri.conf.json`:
- set `bundle.targets: ["nsis"]`;
- in the installer-only `tauri.installer.conf.json`, enable bundling and map the staged helper folder to `helper/` under `bundle.resources` so source builds work without a staged helper;
- set `bundle.windows.nsis.installMode: "currentUser"`;
- add the WebView2 bootstrapper, Start-menu and desktop shortcuts, the license file, and the version from `package.json`.

Create `scribe-rs/scribe-app/scripts/stage-helper.ps1`. It runs `uv run python dev/package_helper.py --variant cpu --out <scribe-app>/src-tauri/resources/helper` from `scribe/`. The output folder is gitignored.

**Steps:** run these commands from `scribe-rs/scribe-app` to stage the helper and build the installer.

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\stage-helper.ps1
npm.cmd run tauri build -- --config src-tauri/tauri.installer.conf.json
```

Record the installer size, build time, install time, and installed file count in `docs/test-log.md`.

**Fallback rule:** if the build fails because of the resources, or installing takes over 5 minutes on the dev machine, stop and report. The owner then decides whether to switch to Inno Setup 7 (D-225 item 1). That switch becomes task IN2b.

**Done when:** the installer installs per-user without a UAC prompt, and the app starts and finds the helper (owner check on the dev machine).

## IN3: Find the bundled helper (routine, Haiku)

**Why:** the packaged app must start the helper from its resources without any user setting.

**Files:** Modify `scribe-rs/scribe-host/src/helper.rs` so that the helper resolution order is: the explicit settings path, then `<resource_dir>/helper`, then the existing fallbacks. `scribe-app` passes in the resource dir. Keep Tauri types out of `scribe-host`.

**Must not change:** the existing resolution tests (`resolve_command` tests in helper.rs keep passing); the dev-tree fallback.

**Steps (test-first):** add resolution tests with temp folders for these cases:
- the resource helper is present and chosen;
- the settings path wins over resources;
- when nothing is found, the result is the existing "no helper found" reason.

**Done when:** `cargo test -p scribe-host` and clippy pass.

## IN4: Uninstall data rules (HIGH-RISK, Sonnet)

**Why:** deleting the wrong folder destroys a user's books. Keeping a 2.7 GB overlay wastes their disk.

**Files:** `scribe-rs/scribe-app/src-tauri/windows/hooks.nsh` captures the checkbox, disables Tauri's automatic app-data cleanup, and calls the installed app's Windows cleanup code from a temporary copy. `tauri.conf.json` enables the hook.

**Rules:**
- During a normal uninstall, check `%LOCALAPPDATA%\Auloud\gpu-overlay` and `%LOCALAPPDATA%\Auloud\gpu-overlay.partial` separately and remove each folder that passes the safety checks.
- Only when the delete-app-data checkbox is ticked, delete `%APPDATA%\Auloud` and `%LOCALAPPDATA%\Auloud\logs`.
- Never delete the workspace or anything under it, whatever the checkbox says.
- If the hook can read the settings file, show the workspace path from it in the uninstall finish text. Otherwise show "Your books folder was kept".
- Keep any app-data cleanup folder that overlaps the workspace, contains links or book data, or cannot be verified. If the install tree itself overlaps the workspace, contains links, or cannot be verified, stop before Tauri removes application files. Update mode skips app-data cleanup.

**Steps:** build every cleanup path from the two environment roots and fixed subfolder names. Use the workspace from settings only to protect directories and show the finish text. For review, Sonnet at high effort reads every stock `RMDir` and `Delete` line and the Rust recursive removal against these rules.

**Done when:** the owner runs the install, creates a workspace with one book, and uninstalls twice: first with the box unticked, then after a reinstall with the box ticked. The owner records which folders remain in `docs/test-log.md`.

## IN5: `gpu-setup` job and `/api/gpu` routes in the helper (HIGH-RISK, Sonnet)

**Why:** GPU rendering is the fast render path (D-185). The job downloads 2.7 GB of NVIDIA wheels and changes what the helper imports. A mistake breaks rendering or installs the wrong CUDA build (D-176).

**Files:**
- Modify `scribe/ui/jobs.py`. Add the new kind `GPU_SETUP_KIND = "gpu-setup"` with no book lock and a global FIFO queue. Cancel deletes `<dir>.partial`, and pause returns `409 bad-state`.
- Modify `scribe/ui/app.py` to add the GPU routes in `docs/api.md` section 7.
- Modify `scribe/cli.py` to add `helper --gpu-overlay DIR`.
- Create `scribe/gpu_overlay.py` with the manifest read and validation, the overlay status, and the pip command line builder.
- Create `scribe/tests/test_gpu_overlay.py` and `scribe/tests/test_ui_gpu.py`.
- Move api.md 9.2 into sections 4 and 7.

**Must not change:** existing job kinds and their behavior; the helper's own `site-packages`; `--device auto` falling back to CPU when CUDA fails (D-177).

**Steps (test-first):**
1. Write unit tests for `gpu_overlay.py` that cover: a valid manifest, a missing manifest, and a version mismatch (`broken`); the pip argv (`--require-hashes`, `--no-deps`, `--only-binary :all:`, `--target <dir>.partial`, the requirements path); detection with `nvidia-smi` present, absent and unreadable. Reuse the `check_gpu` logic from `cli.py` and do not copy it. Move the shared part into `gpu_overlay.py` and call it from both files.
2. Write route tests with an injected fake runner, with no network and no real pip. They cover: 400 without `accept_license`; 409 when no GPU is detected; 409 when the job runs twice; success writes the manifest and renames the partial folder; failure leaves no overlay; cancel removes the partial folder; `DELETE` returns 409 while a job runs.
3. Implement.

**Done when:** `uv run --extra ui pytest tests/test_gpu_overlay.py tests/test_ui_gpu.py tests/test_ui_jobs.py -q -rs` passes with 0 skipped, and `uv run pytest -q` is green.

## IN6: GPU opt-in in the shell and the UI (routine, Haiku)

**Why:** the user needs one clear button, the NVIDIA license before the download, accurate progress, and a restart that loads the overlay.

**Files:**
- Modify `scribe-rs/scribe-host/src/helper.rs`. Always pass `--gpu-overlay`. Set `PYTHONPATH=<overlay>/site-packages` only when `overlay-manifest.json` exists and parses.
- Modify `scribe-rs/scribe-app/src/screens/Settings.svelte` and the wizard to add a GPU panel from `GET /api/gpu`. The panel shows the detected GPU name, the license link and checkbox, an install button with job progress, "Restart helper" after `gpu_done`, and "Remove GPU support".
- Add tests in `scribe-host` for the env and args with and without a valid manifest.
- Add a Playwright spec with fixtures for each overlay state.

**Done when:** `cargo test -p scribe-host`, `npm test` and `npx playwright test tests/gpu.spec.ts` pass. Owner check: on the dev laptop (NVIDIA), install GPU support, restart, render a chapter, and confirm that the job reports the CUDA device.

## IN7: Release checklist and GitHub Release (routine, Haiku prepares; owner publishes)

**Why:** the release must be repeatable, so the owner never has to remember the steps.

**Files:** Create `docs/release.md` with these sections:
- the version bump points (`package.json`, `tauri.conf.json`, `scribe/pyproject.toml`);
- `cargo deny check` and an npm license listing;
- building the installer (IN2) and the Player APKs (`gradlew.bat :app:assembleCoreRelease :app:assembleFullRelease`, signed per `docs/ReleaseSigning.md`);
- writing the SHA-256 sums;
- a release notes template with the SmartScreen note ("Windows may warn that the publisher is unknown: choose More info, then Run anyway; signing is in progress"), the GPU opt-in note, and the license files.

**Done when:** the owner follows `docs/release.md` once from start to finish and fixes any step that was wrong.

## IN8: SignPath Foundation application pack (routine, Haiku prepares; owner applies)

**Why:** SignPath's free code signing removes the "unknown publisher" warning over time. SignPath's terms require a code signing policy page, a privacy note, an uninstaller, and builds from the SignPath pipeline.

**Files:**
- Add a "Code signing policy" section and a short privacy statement ("no telemetry; network use only for model and GPU downloads and the LAN tablet send") to `README.md`.
- Create `docs/signpath.md`. It lists SignPath's requirements with links and how Auloud meets each one. It gives the license per component: Player core Apache-2.0, full GPL-3.0, Scribe AGPL-3.0. Ask SignPath whether per-flavor licensing counts as dual licensing under their terms.
- A GitHub Actions signing workflow is a later task, written only if SignPath accepts.

**Done when:** the owner has submitted the application or decided not to.

**Status:** Deferred by the owner. The [application draft](../signpath.md#draft-for-signpath) is ready. Windows releases can ship unsigned with the SmartScreen note in the [release checklist](../release.md#release-notes-template).

When the owner resumes IN8:

- [ ] Ask SignPath whether the public Scribe ZIPs satisfy the prior-release requirement for NSIS and whether the two Player license flavors qualify.
- [ ] Publish an unsigned NSIS release first if SignPath requires the matching format.
- [ ] Publish the signing policy, submit the application, and record the response.
- [ ] After acceptance, add the GitHub Actions signing workflow and verify a signed Windows installer.

## Owner checks

- Clean-machine install: Windows 11 Home has no Windows Sandbox, so use a VM or a second PC with no Python on PATH.
- SmartScreen behavior of the unsigned installer.
- GPU opt-in and a CUDA chapter render passed on the development laptop (IN6). See the [test log](../test-log.md) for the download retry.
- Uninstall folder rules (IN4) passed on the development PC using a disposable installation and workspace.

## Pinned facts (IN0 fills this)

| Fact | Value | Source URL |
|---|---|---|
| `bundle.windows.nsis.installMode` value for per-user | `"currentUser"` (the default). NSIS requests user privileges, defaults to an install directory under `%LOCALAPPDATA%`, and stores install metadata in HKCU. | [Tauri NSIS configuration](https://v2.tauri.app/reference/config/#nsisconfig), [CLI 2.13.0 NSIS template](https://github.com/tauri-apps/tauri/blob/tauri-cli-v2.13.0/crates/tauri-bundler/src/bundle/windows/nsis/installer.nsi) |
| `bundle.windows.webviewInstallMode` default and options | The default is `{"type":"downloadBootstrapper","silent":true}`, which needs internet when WebView2 is missing. Supported types are `skip`, `downloadBootstrapper`, `embedBootstrapper`, `offlineInstaller`, and `fixedRuntime`. The three installer types accept `silent`. `fixedRuntime` takes a `path`. | [Tauri Windows configuration](https://v2.tauri.app/reference/config/#windowsconfig), [WebView2 installation modes](https://v2.tauri.app/reference/config/#webviewinstallmode) |
| `bundle.resources` directory copy and runtime path | The directory mapping `{"resources/helper/":"helper/"}` copies the contents recursively and preserves the directory structure. With `tauri::Manager` in scope, resolve the helper as `app.path().resource_dir()?.join("helper")`. On Windows the resource directory is the directory containing the installed executable. | [Tauri resource configuration](https://v2.tauri.app/develop/resources/#configuration), [Tauri 2.13.0 resource directory](https://docs.rs/tauri/2.13.0/tauri/path/struct.PathResolver.html#method.resource_dir) |
| What the delete-app-data checkbox removes | When selected outside update mode, Tauri recursively removes the per-user directories `%APPDATA%\app.auloud.scribe` and `%LOCALAPPDATA%\app.auloud.scribe`, using Auloud's bundle identifier. | [CLI 2.13.0 NSIS template](https://github.com/tauri-apps/tauri/blob/tauri-cli-v2.13.0/crates/tauri-bundler/src/bundle/windows/nsis/installer.nsi#L599-L618) |
| NSIS hook macro names and checkbox variable | Set `bundle.windows.nsis.installerHooks` to the hook file, for example `"./windows/hooks.nsh"`. The install and uninstall section hooks are `NSIS_HOOK_PREINSTALL`, `NSIS_HOOK_POSTINSTALL`, `NSIS_HOOK_PREUNINSTALL`, and `NSIS_HOOK_POSTUNINSTALL`. The post-uninstall hook runs after Tauri's data removal. `$DeleteAppDataCheckboxState = 1` selects data removal, including when set by `/DELETEAPPDATA`. `$UpdateMode = 1` identifies an update. | [Extending the Tauri installer](https://v2.tauri.app/distribute/windows-installer/#extending-the-installer), [CLI 2.13.0 NSIS template](https://github.com/tauri-apps/tauri/blob/tauri-cli-v2.13.0/crates/tauri-bundler/src/bundle/windows/nsis/installer.nsi) |
| pip inside python-build-standalone `install_only` | Verified the Windows x64 CPython 3.14.8 archive from release `20261009` against the SHA-256 in `scribe/dev/package_helper.py`. It contains `python/Lib/site-packages/pip/__main__.py` and the `ensurepip` wheel for pip 26.2.1. Packaging can invoke `python -m pip` directly. | [Pinned Python release](https://github.com/astral-sh/python-build-standalone/releases/tag/20261009) |

- IN2 uses `downloadBootstrapper` in silent mode. Windows setup needs internet access when WebView2 is missing. [Tauri WebView2 installation options](https://v2.tauri.app/distribute/windows-installer/#webview2-installation-options)
- IN4 must account for a workspace chosen inside a cleanup directory, including the two directories Tauri removes itself. Check Windows path aliases and directory junctions before enabling recursive removal. Additional cleanup must also respect update mode.
