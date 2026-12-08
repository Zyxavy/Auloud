---
type: process
status: verified
verified: 2026-12-08 at 3bed787
consumes: [../objects/scribe-and-desktop/helper-and-shell.md]
produces: []
---

# Windows installer release

The release workflow packages the Windows desktop app and Python helper into an NSIS installer.

## Inputs and output

The Tauri app, packaged helper, and release assets enter. The installer and its checksum leave the build.

## Steps

1. Set versions and prepare the helper as described in the [release checklist](../../docs/release.md#build-the-windows-installer).
2. Package via the [Tauri NSIS configuration](../../scribe-rs/scribe-app/src-tauri/tauri.conf.json#L27).
3. Generate and check the [SHA-256 sums](../../docs/release.md#write-and-check-sha-256-sums). Use the [installer plan](../../docs/plans/V4-Installer.md) for owner acceptance.

## Change impact

Package layout changes can affect [desktop helper startup](../objects/scribe-and-desktop/helper-and-shell.md). Signing and release metadata changes route through the [release checklist](../../docs/release.md).

## Check

Use the release checklist and record the clean Windows install check in the installer plan.
