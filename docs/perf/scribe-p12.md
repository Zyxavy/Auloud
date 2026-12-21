# Scribe cache storage

## Why loose 24-bit FLAC remains the default

Packed 16-bit FLAC failed the clipping check in all [five paired runs](scribe-p12-cache.jsonl). The boundary fixture sets 48 samples just above 0.995. All 48 still met the threshold after 24-bit decoding. None did after 16-bit decoding, so speech inspection dropped the `clipping` warning. The largest absolute difference between gain multipliers was 0.061456751 on the quiet tone. Packed storage stays experimental. P12 adds neither a Rust cache crate nor a lossy codec.

Each run wrote eight batches of eight synthetic clips, read all 64 back, then pruned to zero entries. All ten runs used the intended backend and completed without errors. The table gives the median and range of per-run totals in milliseconds.

| Operation | Loose 24-bit | SQLite 16-bit |
| --- | ---: | ---: |
| Write 64 clips | 1,409.29 (1,138.26 to 1,568.63) | 403.76 (306.95 to 484.76) |
| Read 64 warm hits | 234.60 (128.01 to 332.05) | 637.87 (452.51 to 1,026.79) |
| Prune and remeasure | 106.78 (62.23 to 142.29) | 54.89 (46.77 to 80.26) |

The table sums file lengths. Each format gave identical totals across all five pairs, including zero bytes for SQLite WAL and shared memory files at each snapshot.

| Cache file bytes | Loose 24-bit | SQLite 16-bit |
| --- | ---: | ---: |
| Before pruning | 6,283,008 | 3,403,776 |
| After pruning | 0 | 16,384 |
| Reclaimed | 6,283,008 | 3,387,392 |

A [separate Windows run](scribe-p12-allocation.jsonl) measured file allocation with `FileStandardInfo.AllocationSize`. In all five pairs, pruning reduced loose allocation from 6,496,488 bytes to zero and packed allocation from 3,403,776 to 16,384 bytes. Packed storage reclaimed 3,387,392 allocated bytes. WAL and shared memory files accounted for zero allocated bytes before and after pruning. These measurements cover cache files only and do not track free space on the volume.

These timings cover cache operations only. The comparison changes both bit depth and storage layout. It cannot isolate the cost of SQLite or predict export time.

## Two-worker runs

In [five paired runs](scribe-p12-workers.jsonl), two distinct worker processes handled eight frames of 32 sentences in each phase. All 256 keys and decoded clips passed verification in every phase. Cold runs had zero cache hits and warm runs had 256. All five SQLite runs preserved the committed clips after a child process exited mid-transaction.

| Format | Phase | Median seconds | Minimum | Maximum |
| --- | --- | ---: | ---: | ---: |
| Loose 24-bit | Cold | 6.086 | 4.764 | 10.424 |
| SQLite 16-bit | Cold | 7.773 | 6.761 | 15.832 |
| Loose 24-bit | Warm | 5.410 | 4.515 | 9.557 |
| SQLite 16-bit | Warm | 13.033 | 5.133 | 13.816 |

Wall time includes startup, interprocess communication, and shutdown. The ranges overlap in both phases. These runs establish no reliable speedup.

## Export and recovery

The [five export pairs](scribe-p12-export.jsonl) show overlapping ranges for every phase. No speedup is established. Build times in seconds include the writer's checks and exclude the separate validation pass. Each cell gives the median and range.

| Phase | Loose 24-bit | SQLite 16-bit |
| --- | ---: | ---: |
| Cold | 19.12 (8.05 to 20.27) | 10.80 (5.81 to 27.70) |
| Forced warm | 8.63 (5.30 to 18.69) | 8.64 (6.37 to 27.13) |
| After private audio cleanup | 4.87 (4.79 to 18.01) | 6.71 (6.26 to 25.37) |
| Interrupted after chapter one | 2.04 (1.90 to 5.28) | 2.08 (1.96 to 4.64) |
| Resume | 9.46 (5.86 to 21.16) | 10.22 (9.30 to 20.16) |

All 40 completed exports validated with identical timed text and 314,170 ms of audio. Within each format, resumed MP3s matched cold builds and cleanup rebuilds matched warm builds. Across formats, only chapter two differed on cold and resumed builds. Both chapters differed on warm and cleanup builds.

The benchmark initially expected at least 25 cache hits on resume. Debugging showed that a trailing space left only 24 exact matches. Each resume preserved chapter one and synthesized 157 of chapter two's 181 sentences.

Each warm export duplicated 2,514,712 logical bytes across two MP3s. Editing both published files left both private copies unchanged.

## Verification

Verified on 2026-12-21 against the P11 base `56211fd`.

The initial checks reproduced three lock defects. A dead owner blocked pruning. A live lock could expire after 24 hours. When two processes tried to recover a stale lock, the second could delete the first process's replacement. After the fixes, competing build and prune child processes produced exactly one owner. A separate check confirmed that an old handle cannot release a newer lock in the same process. The focused run passed 73 tests with two symlink skips and five warnings.

After restoring error handling for blocked work folders, `.\scripts\verify.ps1 scribe` exited 0 in 23m 42s. It reported 1,465 passes, three skips, and five warnings. Two tests lacked symlink privileges and one lacked the `en_US-lessac-low` voice. Ruff found no issues in new files. Existing Ruff findings remain.

Four Chromium tests timed out on the first desktop run. A full retry of `.\scripts\verify.ps1 desktop` exited 0. Svelte reported zero errors and zero warnings. All 66 Node tests, 67 Rust tests, and 91 Chromium tests passed.

## Try packed speech

Scribe uses loose 24-bit FLAC by default. To try packed 16-bit FLAC for new sentences, run these commands in PowerShell from `scribe/` in a fresh session.

```powershell
$env:SCRIBE_CACHE_FORMAT = "sqlite16"
uv run --no-sync python cli.py build ..\MyBook.epub
Remove-Item Env:SCRIBE_CACHE_FORMAT
```

Packed mode checks SQLite first, then tries the existing loose file on a miss or read error. A SQLite write error sends the frame to loose files. Switching back leaves the database in place. Loose mode ignores packed entries and may synthesize those sentences again.

## Inspect and prune a workspace

Point `--work-dir` at the folder containing the book directories. Check the [prune preview](../../README.md#free-space-in-the-speech-cache) before deleting anything.

- `cache stats` counts both formats, including locked books. Stats and `cache prune --dry-run` read lock state without changing it.
- Pruning skips live owners regardless of lock age. It also skips linked locks and locks with uncertain ownership. An empty lock gets a 30-second grace period.
- Before deletion, Scribe checks `.scribe.lock` again under a per-book operating system lock. It can recover the lock if the owner exited or a new process reused its ID. Scribe then holds the book lock while it rechecks and removes eligible entries.
- `cache prune` targets 5 GiB across the workspace. Set `SCRIBE_CACHE_MAX_GB` to change the default or use `--max-gb` for one run. Packed builds also enforce this budget after releasing the build lock. Automatic pruning removes only packed entries.
- Pruning selects the oldest entries first. Loose files use modification time. Packed entries use a last-use timestamp refreshed at most once an hour. An age filter alone selects every older entry. With an explicit size limit, it restricts which entries can count toward the target.
- The limit is soft. Locked books, protected entries, and SQLite overhead can keep usage above the target. The preview estimates savings from entry sizes. A real prune measures the change in file sizes after SQLite's incremental vacuum.

## Publication

Scribe copies chapter MP3s into the bundle. A plain hardlink would let a bundle edit change the private file under `render/audio/`. Read-only links still share the same file if a user restores write access. Removing private copies after publication saves space but requires a later build to recreate missing chapters. Only the benchmark simulates that cleanup.

## Reproduce the comparison

Use Windows PowerShell at the repository root with Rust, uv, ffmpeg, and ffprobe on PATH. Keep Python assertions enabled. Use a fresh output directory for each comparison.

```powershell
cargo build --manifest-path scribe-rs/Cargo.toml --release -p scribe-orchestrator
Set-Location scribe
uv run --locked --extra ui python -m dev.bench_p12_cache --out ../logs/p12/cache.jsonl
uv run --locked --extra ui python dev/bench_p12_workers.py --out ../logs/p12/workers.jsonl
uv run --locked --extra ui python dev/bench_p12_export.py --out ../logs/p12/export.jsonl
```

Each script alternates format order across five pairs. The fixtures use synthetic audio. They cannot establish listening quality on real voices.

| Script | What it measures or checks |
| --- | --- |
| `bench_p12_cache.py` | Round-trip error, speech inspection, gain, cache size, and file bytes reclaimed after pruning. |
| `bench_p12_workers.py` | Cold and warm runs with two orchestrated workers, including startup and shutdown. Checks cache keys, decoded samples, and rollback after a worker exits mid-transaction. |
| `bench_p12_export.py` | Empty workspace, forced warm render, private audio cleanup, and recovery after one chapter. Compares timing, MP3 hashes, and publication isolation. Validation runs separately after the writer's own checks. |

The export script resumes completed pairs in its output file. Reuse that path only to continue the same run.
