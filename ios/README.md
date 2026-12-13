# Check iPad playback

This is the [I0 feasibility build](../docs/V5-iOS-support.md#4-slices). It opens a bundle in place for the current session. Choose a chapter to play its recording or read its text. The preview shows the sentence at the playback position. Playback stops at the end of each chapter. This build does not save the selected folder or reading position.

## Check the parser

Run `swift test` in `ios/AuloudCore` with Swift 6 and the repository's `spec/fixtures` directory present. The tests cover a pause in an MP3 chapter, a partial AAC book, and a malformed manifest.

## Install the probe

1. Follow the [Windows setup plan](../docs/V5-iOS-support.md#4-slices) to prepare Swift, xtool, the iOS SDK and signing in WSL. This build uses iOS 16 as a provisional minimum.
2. In `ios/AuloudPlayer`, run `xtool devices`. If the iPad appears, run `xtool dev`. Otherwise, run `xtool dev build --ipa` and use your Windows sideloader.
3. In Files, make the entire bundle available offline. For the short checks use `spec/fixtures/scribe-golden` and `spec/fixtures/partial-aac-golden`.

## Check audio on the iPad

1. Choose **Open book folder** and select the directory containing `manifest.json`. Play the MP3 sample. Check that **Chapter One** remains visible through the first pause.
2. Open the partial AAC bundle. Play the first chapter, then select the second chapter. Check that it shows text without playback controls.
3. Repeat with a CBR MP3 chapter and an AAC chapter that each last over 30 minutes. For each chapter, lock the screen for 30 minutes and check the title, pause and play controls.
4. Disconnect headphones during playback. Confirm that audio pauses. Start playback again, take a call and check the position after the call. If playback was paused before the interruption, it must stay paused.
5. Record the iPad model, system version, install route, signing and renewal steps, elapsed renewal time, folder provider and both playback results. Keep I0 open until the device checks pass.
