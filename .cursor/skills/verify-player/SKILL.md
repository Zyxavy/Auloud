---
name: verify-player
description: Run Auloud Player APK smoke tests for Android Settings voice search and EPUB import. Use for emulator verification, a dedicated test device, or investigating smoke failures from accessibility XML.
---

# Verify Auloud Player

## Launch

From the repo root, build the APK and install it on a dedicated test emulator.

```powershell
Push-Location player
.\gradlew.bat :app:assembleFullDebug
Pop-Location
adb -s emulator-5554 install -r player/app/build/outputs/apk/full/debug/app-full-debug.apk
```

Substitute the actual serial. To verify Core, build `:app:assembleCoreDebug` and install `player/app/build/outputs/apk/core/debug/app-core-debug.apk`. Both flavors use the same app ID. Run on a disposable emulator, such as a read-only Pixel 8 AVD with snapshots disabled. Use one automation session per device. Set the UI language to English and provide an installed offline English Android TTS voice.

## Doctor

```powershell
adb devices -l
adb -s emulator-5554 shell getprop sys.boot_completed
adb -s emulator-5554 shell pm path app.auloud.player
```

Expect `device`, `1`, and an APK path. Unlock the device before running the suite.

## Drive

Use Python 3.11+ and SDK platform-tools on PATH. On a clean test profile, the runner accepts Android's first-run permission prompt and advances Player's setup wizard. Library is the ready state.

```powershell
python player/tools/player_smoke.py --serial emulator-5554
python player/tools/player_smoke.py --serial emulator-5554 voice-search
python player/tools/player_smoke.py --serial emulator-5554 book-import
```

Use `--allow-physical` with an explicitly selected dedicated physical test device. See the [feature map](features/README.md) for the assertions and preconditions. Add a journey with `@journey("feature-name")` in `player/tools/player_smoke.py`. Reuse `find`, `tap`, and `row` with visible labels or accessibility properties. Register cleanup in `device.cleanups` before changing persistent settings or creating a fixture.

## Evidence

Open `player/build/smoke/<run>/result.txt` for actions and pass/fail results. A failed journey saves its Android hierarchy as XML when available. Use `--screenshot-on-failure` when investigating visual defects. Exit code 1 indicates failure. Keep artifacts local because the hierarchy can contain device UI text.

## Cleanup

The suite cleans up its temporary device files and reverses the voice settings it changes. On success it also deletes the imported test book through Library. A failure during import may leave the uniquely named test book on the disposable device. Stop an emulator you started with `adb -s <serial> emu kill`. Keep the host report under `player/build/smoke`.
