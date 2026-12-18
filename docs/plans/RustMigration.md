# Rust migration verification

Use `perf/rust-migration` for all five phases. Start each comparison at the commit before that phase. Keep the previous implementation as a test reference until the replacement passes. Record the two revisions, commands, raw results, and remaining checks in the phase issue.

| Phase | What must be demonstrated |
| --- | --- |
| [1. Remove redundant work](https://github.com/Zyxavy/Auloud/issues/61) | Check a real MP3 in one probe. Compare validation of the same bundle. Measure Player assembly allocations and test rerender selection after a failed read. |
| [2. Stream Scribe audio](https://github.com/Zyxavy/Auloud/issues/62) | Compare peak memory on long chapters using identical cached speech. Check gains, pauses, timings, cancellation, and resume. |
| [3. Use native audio in Player](https://github.com/Zyxavy/Auloud/issues/63) | Compare the same offline render with Phase 1 Kotlin on the same device. Check both Android flavors and validate the AAC output. |
| [4. Share validation and index books](https://github.com/Zyxavy/Auloud/issues/64) | Compare fixture verdicts and error locations. Check repeated searches before and after edits, including missing terms. |
| [5. Evaluate native workers](https://github.com/Zyxavy/Auloud/issues/65) | Compare cold startup, warm reuse, and native inference independently. Keep Python if the native worker misses the adoption criteria. |

See the [Phase 1 measurements](../perf/rust-migration-phase1.md) for the Python and Kotlin baselines.
The [Phase 2 measurements](../perf/rust-migration-phase2.md) cover cached assembly and concurrent exports in the packaged Windows helper.
The [Phase 3 measurements](../perf/rust-migration-phase3.md) cover compiled Android assembly, AAC validation and the opt-in native builds.
The [Phase 4 measurements](../perf/rust-migration-phase4.md) cover shared validation, MP3 inspection and repeated Player searches.
The [Phase 5 measurements](../perf/rust-migration-phase5.md) compare worker reuse with restarting Kokoro and record the decision to keep job-scoped workers.

## Run after each phase

Run the checks for every affected project. Run both consumers when a shared library changes. Stop on a failed command. Record skipped checks separately.

- Run `git diff --check <base>` at the repository root. Check new files after staging them.
- For Python, run `uv run --locked --extra ui ruff format --check <changed files>` and `uv run --locked --extra ui ruff check <changed files>` in `scribe/`. Run `./scripts/verify.ps1 scribe` at the root for lint, the wheel build, and pytest.
- For Player, check Kotlin indentation, imports, and wrapping against adjacent code. Run `./scripts/verify.ps1 player` at the root for driver tests, both JVM suites, Android lint, release builds, license scans, and manifest checks. Follow the [device runbook](../ui-runbook.md) for hardware evidence.
- For Rust, run `cargo fmt --all -- --check`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace`, and `cargo deny check` in `scribe-rs/`. Exercise packaged bindings on every affected platform.
- For desktop changes, run `./scripts/verify.ps1 desktop` at the root and test the release helper through the desktop app.

## Compare behavior and cost

Use the [bundle fixtures](../../spec/fixtures/) and [parity vectors](../../parity/) before timing a change. Keep independent validation of the exported files. A failed operation never counts as a fast sample.

Alternate at least five runs per version with fixed hardware, inputs, model versions, and concurrency. Separate cold and warm caches. Report the median and range alongside failures. Use the [desktop range adoption rule](../perf/desktop-ranges.md#adoption-rule) for throughput. Report first preview and edit latency separately.

For Player, use the same device, voice pack, chapter, and charge conditions. Record time to first audio, offline render time, allocation volume, peak memory, and interruptions. Keep JVM results separate from device measurements.
