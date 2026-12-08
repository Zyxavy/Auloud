---
type: object
cluster: scribe-and-desktop
universe: live
status: verified
verified: 2026-12-08 at 3bed787
entity: ../../../docs/api.md
---

# Helper API and desktop shell

The Python helper serves the localhost API. The Tauri shell exposes desktop commands and uses `scribe-host` for native jobs.

## Why this shape

The desktop UI uses the documented helper contract for book and render logic. Shell commands own local process and operating-system work such as helper startup and Wi-Fi send.

## Shape

[Helper contract](../../../docs/api.md), [Python routes](../../../scribe/ui/app.py#L319), [Tauri command registration](../../../scribe-rs/scribe-app/src-tauri/src/main.rs#L23), and [host integration](../../../scribe-rs/scribe-app/src-tauri/src/commands.rs#L14) define the boundary.

## Connected to

[The active Tauri app](../../../scribe-rs/scribe-app/) and [typed Rust client](../../../scribe-rs/scribe-client/) have helper-facing code. The retired egui app is a leftover path kept in the [Cargo workspace](../../../scribe-rs/Cargo.toml#L2).

## If you change this

For an API change, update the contract and check Python routes, frontend callers, and typed Rust models where they consume the same endpoint. For a native command, trace registration, caller, and host implementation.

## Surfaces

The Windows desktop app reads helper responses and invokes Tauri commands. The helper starts the [Scribe build](scribe-build.md) for render jobs.

## See

[Helper API](../../../docs/api.md) · [Tauri commands](../../../scribe-rs/scribe-app/src-tauri/src/commands.rs)
