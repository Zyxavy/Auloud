# Performance and Storage Initiative (P1 to P16)

**Branch:** `perf/player-performance` (single branch, one work package per commit).
**Status:** P1 through P4 have Tab A7 measurements. P5 adds device-based voice recommendations. P6 adds verified speech reuse. P7 sizes PDF pages to the reader pane. P8 leaves long playback endurance open. P9 reduced APK size and bundle receipt time. P10 measured chapter discovery, sentence segmentation and PDF text extraction and kept the production importer unchanged. P11 to P15 extend the same initiative to Scribe workspace, cache, validation, large-book scaling and bundle codec efficiency. P16 covers the remaining tablet transfer and playback checks.

## 1. Ground Rules and Prior Decisions

Every work package in this plan follows [agent-workflow.md](../agent-workflow.md) and preserves the decisions already recorded in [DECISIONS.md](../DECISIONS.md):

- **Evidence before defaults:** Compare candidates against their baseline across at least five alternating paired runs with fixed hardware, inputs, model versions and concurrency. Report median and range, preserve raw captures, and treat unmeasured speedups as hypotheses until proven.
- **Hard constraints:** Player stays `minSdk 24`, offline apart from the LAN receiver, with Apache-2.0/MIT/BSD-only dependencies in `core` and one chapter JSON loaded at a time. Scribe runs `ffmpeg` and `ffprobe` as separate processes (never linked).
- **Bundle contract gate:** Never change the bundle format without owner approval, a [03-BundleSpec.md](../03-BundleSpec.md) update, regenerated `scribe-spec` tables and a `DECISIONS.md` entry first.
- **Dependency gate:** Ask before adding or upgrading any dependency; check license compatibility and `minSdk 24` support first.
- **Prior decisions to respect:**
  - **D-252:** Keep the float32 assembly spool in Scribe; even a 24-bit FLAC round trip alters samples.
  - **D-254:** Keep Player native audio (`player-audio`) opt-in until 32-bit ARM (`armeabi-v7a`) behavior and battery cost are measured.
  - **D-255:** Keep `ffprobe` authoritative until native MP3 frame inspection matches `ffprobe` duration within the 50 ms spec tolerance and proves corruption parity.
  - **D-257:** Keep Kokoro workers scoped to one job (no persistent idle worker).
- **Branch hygiene:** Stage only files owned by the active work package on `perf/player-performance`.

## 2. Measured Baselines and Observed Hotspots

These figures come from existing benchmark reports and local workspace inspection (2026-12-18 to 2026-12-19):

| Surface | Observed Baseline | Reference |
| --- | --- | --- |
| Player EPUB 100-ch import (Tab A7) | 658 ms first available (-27.4% vs. P1), 1,258 ms complete, 70.7 MiB peak PSS | [player-p2.md](../perf/player-p2.md) |
| Player PDF 100-pg import (Tab A7) | 2,526 ms first available (-5.0% vs. P1), 2,783 ms complete, 84.3 MiB peak PSS | [player-p2.md](../perf/player-p2.md) |
| Player offline assembly (Tab A7) | Rust `player-audio`: -41.0% CPU, -48.0% ART alloc (opt-in only, 32-bit + battery open) | [rust-migration-phase3.md](../perf/rust-migration-phase3.md) |
| Player Core release APK | 10.36 MB total; `org/bouncycastle/pqc/**` accounts for 4.04 MB compressed (7.97 MB raw, 39%) | Workspace APK audit |
| Player Full release APK | 62.20 MB total; uncompressed dual-ABI `libonnxruntime.so` + `libsherpa-onnx-*.so` = 52.9 MB | Workspace APK audit |
| Scribe 20-ch warm export validation | 5.53 s of 10.03 s total wall time (55%) spent in sequential `ffprobe.exe` calls | [rust-migration-phase5.md](../perf/rust-migration-phase5.md) |
| Scribe pre-assembly speech inspection | ~380 ms / 100 sentences in NumPy (`speech_check.py`), slower than FLAC replay (275 ms) | [rust-migration-phase2.md](../perf/rust-migration-phase2.md) |
| Scribe local sentence caches | 180,445 loose 24-bit `.flac` files = 34.96 GiB (single book up to 83,819 files / 18.25 GiB) | Workspace + 200-file sample |
| Scribe 16-bit FLAC cache sample | 200 sampled files: 42.10 MB to 19.23 MB (-54.33%), 0 sample-count diffs, max 1 PCM16 LSB diff | Senior review experiment |
| Scribe monolithic `script.json` | 54.6 MB to 157.1 MB per large webnovel; parsed whole by UI and build | Workspace audit |
| Scribe workspace library scan | `books.py` runs 6 unpruned `rglob()` walks, hashes sources, parses `script.json`, and runs `validate_bundle_safe()` with `ffprobe` on every bundle | `scribe/ui/books.py:134,165,624` |

## 3. Unified Issue Map (P1 to P16)

| Issue | Scope | Component | Status / Role |
| --- | --- | --- | --- |
| [#66 P1](https://github.com/Zyxavy/Auloud/issues/66) | Establish device performance baselines | Player | Baseline recorded (Tab A7) |
| [#67 P2](https://github.com/Zyxavy/Auloud/issues/67) | Prepare EPUB and PDF chapters incrementally | Player | Measured; remaining discovery cost feeds P10 |
| [#68 P3](https://github.com/Zyxavy/Auloud/issues/68) | Benchmark neural voice packs on Android | Player | [Measured](../perf/player-p3.md), listening deferred |
| [#69 P4](https://github.com/Zyxavy/Auloud/issues/69) | Stream neural speech with a bounded audio buffer | Player | [Bounded PCM playback](../perf/player-p4.md), measured on the Tab A7. Physical headset check open |
| [#70 P5](https://github.com/Zyxavy/Auloud/issues/70) | Offer voice quality tiers and device recommendations | Player | [Offline voice choices](../perf/player-p5.md) and [paired installation](../perf/player-p5-lan.md) |
| [#71 P6](https://github.com/Zyxavy/Auloud/issues/71) | Reuse speech for replay and offline rendering | Player | [Bounded SQLite replay and render cache](../perf/player-p6.md). Keep the recovery spool |
| [#72 P7](https://github.com/Zyxavy/Auloud/issues/72) | Reduce reader allocations and PDF bitmap memory | Player | [Reader and PDF measurements](../perf/player-p7.md) |
| [#73 P8](https://github.com/Zyxavy/Auloud/issues/73) | Verify battery, thermal and screen-off playback | Player | [32-bit trials](../perf/player-p8.md) passed parity. Energy unresolved, Kotlin remains the default (D-263) |
| [#74 P9](https://github.com/Zyxavy/Auloud/issues/74) | Measure startup profiles, APK footprint and LAN transfer | Player | [Release and transfer trials](../perf/player-p9.md) cover APK contents, startup, receiver buffers and P15 payloads |
| [#75 P10](https://github.com/Zyxavy/Auloud/issues/75) | Evaluate remaining Rust and native candidates | Player + Shared | [Trials complete](../perf/player-p10.md). Keep full discovery before publication, existing segmenters and PDFBox. |
| [#77 P11](https://github.com/Zyxavy/Auloud/issues/77) | Scribe workspace and draft performance | Scribe | [Five paired reruns](../perf/scribe-p11.md) measured median refresh at 1.53 s before and 0.052 s after for ten books. Scribe and desktop verification passed. |
| [#78 P12](https://github.com/Zyxavy/Auloud/issues/78) | Scribe speech cache and storage | Scribe | [Verified 2026-12-21](../perf/scribe-p12.md#verification). Packed storage remains opt-in. |
| [#79 P13](https://github.com/Zyxavy/Auloud/issues/79) | Scribe validation and audio processing | Scribe + Rust | [Measured probe reuse and Rust speech inspection](../perf/scribe-p13.md). FFprobe stays authoritative under D-255. |
| [#80 P14](https://github.com/Zyxavy/Auloud/issues/80) | Large-book scalability | Scribe | [Paired measurements](../perf/scribe-p14.md) showed median open time for 2,000 chapters fell from 1.5726 s to 0.0394 s. Total export times overlapped. Scribe and desktop verification passed with three Scribe skips. |
| [#81 P15](https://github.com/Zyxavy/Auloud/issues/81) | Bundle codec and transfer efficiency | Spec + Both | [Host and Tab A7 results](../perf/scribe-p15.md) cover opt-in Opus and source omission. Tab E, Wi-Fi, and AAC listening checks remain open. |
| P16 | Measure tablet transfer, import and playback compatibility | Player | [Tab A7 USB and Wi-Fi transfers](../perf/player-p16.md#tab-a7-transfer-results) passed all 40 imports. Tab E trials and imported-book listening are pending. Exact API 24 coverage remains open. |

## 4. Recommended Execution Order

| Order | Work | Dependency / Notes |
| --- | --- | --- |
| 1 | P3 (#68) neural voice sweep | Measurements complete, listening deferred |
| 2 | P4 (#69) and P5 (#70) streaming and voice tiers | P4 and P5 share verified P3 models. P5 checks speed locally |
| 3 | P11 (#77) Scribe workspace and draft performance | Independent of tablet hardware; can run whenever tablet is unavailable |
| 4 | P12 (#78) Scribe cache pruning and packed storage | Independent of tablet hardware |
| 5 | P6 (#71) Player speech reuse and packed spool | Shares verified local speech between P4 playback and offline rendering |
| 6 | P13 (#79) Scribe validation and speech inspection | Independent of tablet hardware |
| 7 | P7 (#72), P8 (#73), P9 (#74) reader, endurance, native audio, APK and transfer | Requires Tab A7 (plus 32-bit check for D-254) |
| 8 | P10 (#75) lazy ingest, shared Rust core and PDFium benchmark | Reviews P1 to P9 first; isolate lazy algorithm before native rewrite |
| 9 | P14 (#80) chapter-indexed draft storage | Builds on P11 metadata patterns |
| 10 | P15 (#81) Opus bundles, 32k AAC and optional source omission | [D-268](../DECISIONS.md#d-268-opt-in-pc-exports-use-bundle-version-13) defines the PC export options |
| 11 | P16 tablet transfer and compatibility | Reuse the P15 bundles on both tablets over private Wi-Fi |
| 12 | Experimental: Kokoro CUDA mixed-precision spike | Optional research probe under P13 only if profiling justifies it |

## 5. Detailed Work Package Specs (New and Expanded Scope)

### P11 (#77): Scribe Workspace and Draft Performance
- **Library validation decoupling (`scribe/ui/books.py`):** Stop calling `validate_bundle_safe()` with `ffprobe` on every library refresh. Persist the last verified bundle verdict alongside its manifest digest and file stats; display clearly whether a bundle is verified or needs revalidation. Keep full validation on explicit Validate, Publish, and Transfer actions. Cache source SHA-256 against `(path, size, mtime_ns)` to avoid re-hashing unchanged EPUB/PDF files on every scan.
- **Pruned workspace traversal (`scribe/ui/books.py`):** Replace the six `Path.rglob()` loops in `find_source_files` with a single `os.walk()` pruning `SKIP_DIR_PARTS` and hidden directories in place so `.scribe/*/cache/` is never entered.
- **Bounded event tail (`scribe/ui/books.py`):** Replace full-file `events.jsonl` reads in `read_events_tail` with a reverse-seek reader that tolerates incomplete or oversized trailing lines.
- **Draft metadata sidecar (`scribe/draft.py`, `scribe/ui/books.py`):** Write `draft_meta.json` (book id, title, author, chapter count, total sentences, `source_sha256`, `attribution_rules_version`, `script_mtime_ns`, `script_size`) alongside `script.json`, with stale-metadata fallback to `script.json`.
- **Compact internal JSON:** Use deterministic compact JSON (`separators=(",", ":")`, `sort_keys=True`) for `script.json` and `render/text/*.json` while preserving twice-run byte-identity tests.
- **Batched spaCy attribution (`scribe/text/speakers.py`, `scribe/text/attribution.py`):** Profile repeated paragraph parses first; deduplicate `Doc` instances per unique paragraph within a chapter and batch via `nlp.pipe()` with strict byte-identical output parity on all golden and dialogue tests.

### P12 (#78): Scribe Speech Cache and Storage

[Cache and export measurements](../perf/scribe-p12.md) support keeping loose 24-bit FLAC and independent chapter copies. Packed storage remains opt-in because it missed clipping near the threshold. Full Scribe verification passed with 1,465 passes and three skips. Desktop verification passed on a full retry after four Chromium timeouts.

- **Visibility and safe pruning (`scribe/tts/cache.py`, `scribe/cli.py`):** Add `scribe cache stats` and `scribe cache prune [--max-gb N] [--older-than-days D] [--dry-run]`, refusing to evict entries belonging to any book holding a live `.scribe.lock`.
- **Packed 16-bit FLAC candidate (Python stdlib `sqlite3` first):**
  - Store compressed 16-bit FLAC blobs in a WAL-mode SQLite database (`PRAGMA journal_mode=WAL`, `PRAGMA busy_timeout=10000`, `PRAGMA auto_vacuum=INCREMENTAL`), committing once per `synth_batch` frame to support concurrent `scribe-orchestrator` workers cleanly.
  - Keep read-through compatibility for existing loose 24-bit `.flac` files and preserve the float32 assembly spool (D-252).
  - Enforce a configurable 5 GiB soft workspace cap that protects active/in-progress books during temporary overruns and measures actual physical disk reclamation (`incremental_vacuum`).
  - Benchmark and verify speech inspection (`speech_check.py`), clipping detection, quiet voices, gain scaling, cold/warm exports and interrupted renders before changing the default. Defer lossy Opus sentence caching and any Rust cache crate until SQLite numbers show a need.
- **Publication storage (`scribe/bundle/writer.py`):** Do not use unprotected plain hardlinks that allow external bundle edits to mutate private `render/audio/` files. Evaluate safe alternatives (such as optional post-publish `render/audio/` cleanup or read-only opt-in linking) separately.

### P13 (#79): Scribe Validation and Audio Processing

[Five paired runs](../perf/scribe-p13.md) reduced median synthetic 50-chapter export time from 28.154 to 19.082 s cold and 18.272 to 10.257 s warm. SHA-256 checks allow one FFprobe call per chapter per build. Explicit validation still probes every rendered chapter. Rust speech inspection matched NumPy's ordered reason lists in all measured rounds.

The native MP3 inspector matched all ten clean durations after trimming delay and padding but accepted ten damaged payloads. Keep FFprobe authoritative under D-255. Defer native M4A parsing until device bundle usage justifies the maintenance cost. Kokoro CUDA precision stays unchanged.

Only investigate mixed precision if profiling warrants it. Keep LayerNorm, STFT and iSTFT in FP32. Require listening and signal-to-noise checks and at least 20% wall-time improvement.

### P14 (#80): Large-Book Scalability
- Use [chapter offsets in `script_meta.json`](../perf/scribe-p14.md) to read only the chapters needed for UI views, cast updates and range renders (`--chapters 201-220`). Keep the complete `script.json` readable by older Scribe versions.
- Keep transparent read-compatibility for legacy `script.json` directories and verify peak RSS, open latency and range-build startup on 100-chapter and 2,000-chapter synthetic fixtures.

### P15 (#81): Bundle Codec and Transfer Efficiency (Governed Spec Evolution)

The [bundle spec](../03-BundleSpec.md) reserves 1.3 for PC exports with 32 kbps mono Ogg Opus, explicit source omission, or both. Keep 1.1 and 1.2 MP3 defaults and the 2.0 device speaker rules.

The [host comparison](../perf/scribe-p15.md#host-results) measured a 49.038% audio reduction, short of the 50% goal. After the decoder pre-roll adjustment, [all 300 Tab A7 seeks](../perf/scribe-p15.md#final-tab-a7-playback-results) met the 50 ms limit across a 30-minute chapter. Synthetic Opus taps and short screen-off progress checks passed. The tablet lacked a private Wi-Fi address for transfer and import timing. Tab E checks remain open. In a [blind comparison](../perf/scribe-p15.md#blind-listening-comparison), one listener heard no noticeable difference between 64 kbps MP3 and either Opus rate. The comparison excluded AAC. Opus at 24 kbps and AAC-LC at 32 kbps remain benchmark-only.

### P16. Tablet transfer and playback compatibility

Follow the [P16 measurement procedure](../perf/player-p16.md) on Tab A7 and Tab E. Report five paired MP3 and Opus trials per source policy for each tablet. Keep client, receiver and Room timings separate. Record seek accuracy, sentence taps and screen-off progress alongside listening observations. Keep exact API 24 results separate from Tab E (API 25). Hardware evidence remains open.

### Expanded Player Scope in Existing Issues (#71, #73, #74, #75)
- **P6 (#71):** Evaluate packed per-chapter or SQLite speech reuse/spool storage with byte-bounded LRU eviction and native `SpoolPcm` in `player-audio`.
- **P8 (#73):** Add 32-bit ARM (`armeabi-v7a`) and battery comparison between native (`player-audio`) and Kotlin offline assembly; fix `build.gradle.kts:15` so `-PauloudNativeAudio=false` actually disables it; revisit D-254 only after hardware gates pass.
- **P9 (#74):** Benchmark `org/bouncycastle/pqc/**` exclusion across real PDF operations, measure `useLegacyPackaging` and optional per-ABI splits across APK download size, installed footprint and cold startup, and collect codec transfer baselines alongside the 8/32/64/128 KiB buffer sweep.
- **P10 (#75).** Lazy Kotlin discovery found chapter one earlier on the 100-unit books. Safe publication and recovery after a later failure still need testing. Rust matched Player on all 78 cases on both ARM ABIs but matched Scribe on only 40 of 42, so keep separate segmenters. PDFium extracted text faster. A wider document sample, release size comparison and native license review remain prerequisites for replacing PDFBox.

## 6. Verification Checklist per Package

- **Player packages:** `git diff --check`, `./scripts/verify.ps1 player` (driver tests, Core + Full JVM suites, lint, both release builds, `licenseScan`, `releaseManifestCheck`), plus Tab A7 / Tab E instrumentation where hardware evidence is required.
- **Scribe packages:** `git diff --check`, `uv run --locked --extra ui ruff check` and `ruff format --check`, `./scripts/verify.ps1 scribe` (all shards) and `./scripts/verify.ps1 desktop` when helper/UI behavior changes.
- **Rust packages:** `cargo fmt --all -- --check`, `cargo clippy --workspace --all-targets --locked -- -D warnings`, `cargo test --workspace --locked`, and `cargo deny check` in `scribe-rs/`.
- **Record keeping:** Preserve raw benchmark captures under `docs/perf/`, record accepted policy/format changes in `docs/DECISIONS.md`, and keep missing hardware evidence explicitly open.
