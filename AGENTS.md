# Auloud

Scribe turns ebooks into multi-voice audiobooks on Windows. Player reads them aloud on Android with synchronized text and can render or stream chapters using on-device voices.

Before changing this repo, read the [agent workflow](docs/agent-workflow.md), the [bundle spec](docs/03-BundleSpec.md), and the [roadmap](docs/04-Roadmap.md). Use the [work-package contract](CONTEXT.md) to choose the slice plan and its checks.

| Task | Start here |
| --- | --- |
| Trace a change across components | [System map](map/AGENTS.md) |
| Work on the Android Player | [Player design](docs/06-PlayerDesign.md) and [Kotlin project](player/) |
| Work on Scribe rendering or the CLI | [Scribe JSON contract](docs/cli-agent-contract.md), [Scribe design](docs/05-ScribeDesign.md) and [Python project](scribe/) |
| Work on the Scribe desktop app | [Tauri plan](docs/plans/V4-TauriShell.md), [helper API](docs/api.md), and [desktop project](scribe-rs/scribe-app/) |
| Work on Windows installation | [Installer plan](docs/plans/V4-Installer.md) and [release checklist](docs/release.md) |
| Work on casting or attribution | [Casting plan](docs/plans/V4-Casting.md) |
| Run setup, troubleshooting, or tablet UI checks | [UI runbook](docs/ui-runbook.md) |
| Check a prior decision or the v3 release | [Decision log](docs/DECISIONS.md) and [v3 roadmap](docs/archive/v3/10-V3Roadmap.md) |
