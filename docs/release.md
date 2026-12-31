# Auloud release checklist

Build from the commit the release tag will point to. Record the commit and the Windows and Player versions in the release notes. The maintainer creates the tag and publishes the GitHub Release.

## Set versions

| File | Check |
| --- | --- |
| [Scribe package.json](../scribe-rs/scribe-app/package.json) | Set the desktop version and sync the npm lockfile. |
| [Tauri configuration](../scribe-rs/scribe-app/src-tauri/tauri.conf.json) | Keep `version` pointing at `../package.json`. This sets the Windows installer version. |
| [Desktop Cargo.toml](../scribe-rs/scribe-app/src-tauri/Cargo.toml) | Match the desktop package version and sync the Cargo lockfile. |
| [Scribe pyproject.toml](../scribe/pyproject.toml) | Match the helper version in `scribe/cli.py` and `scribe-rs/scribe-orchestrator/Cargo.toml`. Sync both lockfiles. |
| [Player build.gradle.kts](../player/app/build.gradle.kts) | Set `versionName`, increase `versionCode`, and update the tag reference in the [full APK source offer](../player/app/src/full/assets/SOURCE_OFFER.txt). |

Review the lockfile diffs before building. Version changes should leave unrelated dependency pins at their existing versions.

## Check dependency licenses

- Run `cargo deny check` from `scribe-rs`. Review the advisories, bans, licenses, and sources results before publishing.
- From `scribe-rs/scribe-app`, install the exact npm dependencies and export their declared licenses. Review the list against the [license inventory](08-Licenses.md), including packages with missing license fields.

```powershell
npm.cmd ci
if ($LASTEXITCODE -ne 0) { throw 'npm ci failed' }
$npmTree = (npm.cmd query '*') -join "`n"
if ($LASTEXITCODE -ne 0) { throw 'npm query failed' }
$packages = ConvertFrom-Json -InputObject $npmTree
$packages | Where-Object { $_.location } |
    Select-Object name, version, license | Sort-Object name, version -Unique |
    Export-Csv -NoTypeInformation ../../logs/npm-licenses.csv
```

Keep the CSV with the release review records. Check the [Player license files](../player) and the notices and source offer bundled in the full APK.

## Build the Windows installer

Run from `scribe-rs/scribe-app` on Windows. Staging builds a fresh CPU helper for the installer, with the hash-pinned GPU requirements kept for opt-in setup.
It builds the release orchestrator with Cargo, compares its version with Scribe and records its SHA-256 in `helper-manifest.json`.

```powershell
npm.cmd run check
if ($LASTEXITCODE -ne 0) { throw 'Svelte checks failed' }
npm.cmd test
if ($LASTEXITCODE -ne 0) { throw 'Frontend tests failed' }
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\stage-helper.ps1
if ($LASTEXITCODE -ne 0) { throw 'CPU helper staging failed' }
npm.cmd run tauri build -- --config src-tauri/tauri.installer.conf.json
if ($LASTEXITCODE -ne 0) { throw 'Windows installer build failed' }
```

The installer is `scribe-rs/target/release/bundle/nsis/Auloud Scribe_<desktop-version>_x64-setup.exe`. Staging generates `src-tauri/resources/licenses` with Scribe's third-party notices, license texts, and source offer. The installer copies them beside the app. Check install and first launch on a clean Windows 11 machine or VM. Confirm WebView2 setup when the runtime is missing, model download, a CPU chapter render, and the in-app license documents. Use the [installer plan](plans/V4-Installer.md) for SmartScreen, CUDA opt-in, and workspace-preserving uninstall checks.

## Check a clean Windows install

1. Copy the installer and [check-install.ps1](../scribe-rs/scribe-app/scripts/check-install.ps1) to a Windows 11 VM or PC without Python on PATH. Install as a normal user. Record any SmartScreen or administrator prompt.
2. Run `powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\check-install.ps1` beside the script. If you chose another location, add `-InstallDir "C:\path\to\Auloud Scribe"`. The script reads the installed helper and license files and compares their SHA-256 hashes with the bundled manifests.
3. Open Scribe. Choose **Continue** and **Download voices**. Cancel during the second file. Confirm the first file stays verified and the retry size drops to the remaining file.
4. Retry the download. Confirm both files show **Verified**. Choose **Play sample**, listen to it, and finish setup with **cpu**.
5. Restart the app. Confirm it opens the Library. Render a chapter and open the license documents in Settings. Record the Windows version, installer hash, and results in the [test log](test-log.md).

## Build the signed Player APKs

Configure the existing Player release key using [release signing](ReleaseSigning.md). Keep the keystore and local signing properties outside release assets. Run from `player`.

```powershell
.\gradlew.bat --no-daemon :app:assembleCoreRelease :app:assembleFullRelease
if ($LASTEXITCODE -ne 0) { throw 'Player APK build failed' }
.\gradlew.bat --no-daemon :app:licenseScan :app:releaseManifestCheck
if ($LASTEXITCODE -ne 0) { throw 'Player release checks failed' }
.\gradlew.bat --no-daemon :app:testCoreDebugUnitTest :app:testFullDebugUnitTest
if ($LASTEXITCODE -ne 0) { throw 'Player unit tests failed' }
```

The outputs are `app/build/outputs/apk/core/release/app-core-release.apk` and `app/build/outputs/apk/full/release/app-full-release.apk`. A successful build can still use the debug key. Run Android SDK `apksigner verify --verbose --print-certs` on both APKs and match the signer SHA-256 fingerprint to the previous signed release. Run the tablet smoke checklist in [release signing](ReleaseSigning.md) with the APKs intended for publication.

## Write and check SHA-256 sums

Run [stage-release.ps1](../scribe-rs/scribe-app/scripts/stage-release.ps1) from the repository root. Supply the 64 hexadecimal digits of the trusted release certificate fingerprint. Use a new destination each time. Set `-ApkSigner` to the Android SDK tool path if you use another build-tools version.

```powershell
$signer = Read-Host 'Previous Player release certificate SHA-256'
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scribe-rs\scribe-app\scripts\stage-release.ps1 -SignerSha256 $signer -Destination .\logs\release-candidate
if ($LASTEXITCODE -ne 0) { throw 'Do not upload this folder. Staging failed.' }
```

The script checks both APK signatures and version metadata. It stages the installer, both APKs, Scribe's generated license archive, and the separate licenses and notices. It writes `SHA256SUMS.txt` last. Confirm the hashes match the final uploads. Link the corresponding source for the release tag and follow the full APK source offer in [release signing](ReleaseSigning.md).

## Release notes template

```markdown
## Downloads

- Auloud Scribe <desktop-version> for Windows 11 x64
- Auloud Player <player-version> core APK
- Auloud Player <player-version> full APK with Piper and Kitten voices
- SHA256SUMS.txt and license files

## Android setup

Download one APK. Choose Core for Android system voices or Full for offline Piper and Kitten voices.
Compare its SHA-256 hash with SHA256SUMS.txt. Open the APK in Files.
If Android prompts you, allow this file manager to install unknown apps.
Choose Install. Turn that permission off again after installation.
For an update, install over the existing app to keep your reading history.

## Windows setup

Open Auloud Scribe after installation and choose Download voices.
Both Kokoro files must show Verified before you can play the sample.
If WebView2 is missing, Windows setup downloads it from Microsoft.
Windows may warn that the publisher is unknown. If the SHA-256 hash matches
and you trust this release, choose More info, then Run anyway.
Code signing is in progress.

## Optional NVIDIA rendering

CPU rendering is available with the standard install. On a compatible
NVIDIA PC, open Settings, review and accept the NVIDIA terms, and install
GPU support. The CUDA packages download about 1.73 GB and use about
2.7 GB after installation. Restart the helper when prompted.

## Changes

- <User-facing change>

## Code signing policy

See the [Auloud code signing policy](https://github.com/Zyxavy/Auloud#code-signing-policy) for signing and privacy details.

## Source and licenses

Source: <release tag or corresponding source link>
Licenses and notices: <Scribe, Player core, and Player full asset links>
```

Create a draft GitHub Release for the verified tag, attach the final assets, and preview the notes and asset links. Publish after the build, signing, license, checksum, and device checks pass.
