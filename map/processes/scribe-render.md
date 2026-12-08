---
type: process
status: verified
verified: 2026-12-08 at 3bed787
consumes: [../objects/scribe-and-desktop/scribe-build.md, ../objects/scribe-and-desktop/helper-and-shell.md]
produces: [../objects/bundle-and-fixtures/book-bundle.md]
---

# Scribe render

The Windows app submits a build job and observes progress while the Python build creates a validated bundle.

## Inputs and output

A source book, its cast, and a render selection enter the build. The output is a bundle for inspection or transfer.

## Steps

1. Submit the render request to the [helper build route](../../scribe/ui/app.py#L796). Read job updates from the [events route](../../scribe/ui/app.py#L1061).
2. Run the [build](../../scribe/build.py#L1426), which resolves settings and hands chapter results to the [writer](../../scribe/build.py#L2299).
3. Gate the staged result with [validation](../../scribe/bundle/writer.py#L491) before publishing it.

## Change impact

Job or progress changes hit the [helper and desktop interface](../objects/scribe-and-desktop/helper-and-shell.md). Render and cache changes hit the [build](../objects/scribe-and-desktop/scribe-build.md). Output changes hit the [bundle](../objects/bundle-and-fixtures/book-bundle.md).

## Check

Use [Scribe tests and bundle validation](../../docs/agent-workflow.md#commands) and the [first-render runbook](../../docs/ui-runbook.md#first-render-and-transfer).
