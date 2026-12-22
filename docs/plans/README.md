# Slice plans

[Android Player PDF reader and screen-off speech](PlayerPdfReader.md) tracks PDF1 through PDF9 and [GitHub tracker #83](https://github.com/Zyxavy/Auloud/issues/83).

[Rust migration](RustMigration.md) tracks the five phases on `perf/rust-migration` and their verification checks.

[Performance and storage initiative](PerformanceInitiative.md) tracks P1 to P16 on `perf/player-performance` across Player (#66 to #75 and P16) and Scribe (#77 to #81), including baselines, prior decision gates, and verification rules.

[Scribe rendering WP4](../perf/dispatch.md) compares fixed and shared GPU dispatch on the [WP3 desktop benchmark](../perf/desktop-ranges.md). [WP5](../perf/chapter-pipeline.md) measures how soon a validated private chapter is available while synthesis continues. [WP6](../perf/speech-reuse.md) checks speech reuse across ranges and cast edits. [WP7](../perf/speech-review.md) measures sentence inspection and verifies a single repair in chapter 207. [WP8](../perf/listen.md) measures first playback while rendering a range. [WP9](../perf/narration.md) checks pacing and pronunciation across overlapping exports. The rendering work packages use a separate numbering sequence from the reader features.

Open plans live here, including the Tauri app plans `V4-TauriShell.md` (desktop shell, D-222, D-223), `V4-Installer.md` (installer and first run, D-225) and `V4-Casting.md` (casting accuracy, D-226).

[Reader and Scribe next work packages](ReaderAndScribeNext.md) proposes the Player reading features, local LLM attribution, and the next render batching benchmark. `RenderThroughput.md` records the earlier RT5 proposal. D-216 rejected that multi-sentence inference approach after a benchmark.

Completed plans are archived per version: v1 in `../archive/v1/plans/`, v2 in `../archive/v2/plans/`, v3 (Slices 14 to 22) in `../archive/v3/plans/`.
