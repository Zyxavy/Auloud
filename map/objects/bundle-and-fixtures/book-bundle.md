---
type: object
cluster: bundle-and-fixtures
universe: live
status: verified
verified: 2026-12-08 at 3bed787
entity: ../../../docs/03-BundleSpec.md
---

# Book bundle

A book bundle is the directory that carries a book's manifest, chapter text, and any rendered audio between Scribe and Player.

## Why this shape

The manifest gives the apps a book-level entry point while chapter files let playback load text one chapter at a time.

## Shape

The [bundle spec](../../../docs/03-BundleSpec.md#3-manifestjson) defines versions and render states. The Python [Manifest model](../../../scribe/bundle/models.py#L337) and the Android [bundle validator](../../../player/app/src/main/java/app/auloud/player/bundle/BundleValidator.kt#L103) implement the contract.

## Connected to

Scribe [writes](../../../scribe/bundle/writer.py#L230) and [validates](../../../scribe/bundle/validate.py#L248) bundles. Player imports them and can finalize [on-device renders](../../../player/app/src/main/java/app/auloud/player/render/RenderFinalize.kt).

## If you change this

Check both validators and the [shared fixtures](shared-fixtures.md) for manifest changes. For timing and audio changes, also trace [Player playback](../../processes/player-bundle-playback.md).

## Surfaces

The Python CLI, desktop render jobs, and Android Player exchange or inspect this format.

## See

[Bundle spec](../../../docs/03-BundleSpec.md) · [Companion spec path](../../../spec/bundle.md)
