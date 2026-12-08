---
type: process
status: verified
verified: 2026-12-08 at 3bed787
consumes: [../objects/bundle-and-fixtures/book-bundle.md]
produces: [../objects/player/storage-and-playback.md]
---

# Player bundle import and playback

Player validates and imports a bundle into the library, then opens it for rendered or live playback.

## Inputs and output

A bundle enters through an import path. The result is an indexed book and a chapter playback session when the reader opens it.

## Steps

1. Follow the [import launcher](../../player/app/src/main/java/app/auloud/player/ImportLauncher.kt#L147) and [bundle validator](../../player/app/src/main/java/app/auloud/player/bundle/BundleValidator.kt#L103).
2. Persist the book through [the library repository](../../player/app/src/main/java/app/auloud/player/data/RoomLibraryRepository.kt#L46).
3. Load the book in [PlaybackService](../../player/app/src/main/java/app/auloud/player/playback/PlaybackService.kt#L450), which routes chapters through rendered and live playback.

## Change impact

Check the [bundle](../objects/bundle-and-fixtures/book-bundle.md) for format rules and [storage and playback](../objects/player/storage-and-playback.md) for access and routing.

## Check

Use both Player unit-test flavors. Follow the [tablet UI runbook](../../docs/ui-runbook.md#player-ui-runbook-tablet) for owner checks.
