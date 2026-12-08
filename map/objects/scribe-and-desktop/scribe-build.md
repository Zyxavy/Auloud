---
type: object
cluster: scribe-and-desktop
universe: live
status: verified
verified: 2026-12-08 at dd116c5
entity: ../../../scribe/build.py
---

# Scribe build

The Python build module plans chapters and turns the source, cast, and render settings into a book bundle.

## Why this shape

Voice resolution and chapter fingerprints live beside the build so an incremental rebuild can determine which cached audio still matches the requested render.

## Shape

[Script preparation](../../../scribe/build.py#L527), [voice resolution](../../../scribe/build.py#L608), [chapter freshness](../../../scribe/build.py#L1001), and [run_build](../../../scribe/build.py#L1426) anchor the main path.

## Connected to

The [helper build endpoint](../../../scribe/ui/app.py#L796) starts desktop work. The build hands the result to the [bundle writer](../../../scribe/build.py#L2299).

## If you change this

Check the plan and cache for changes to selection or voice settings. Follow the [bundle contract](../bundle-and-fixtures/book-bundle.md) for output changes and the [render process](../../processes/scribe-render.md) for job changes.

## Surfaces

The Scribe CLI and desktop render workflow call the Python build path. The CLI can also request [local speaker suggestions](../../../scribe/text/speaker_suggestions.py) for low-confidence draft quotes. Approved suggestions use the existing cast override flow.

## See

[Build module](../../../scribe/build.py) · [Scribe design](../../../docs/05-ScribeDesign.md)
