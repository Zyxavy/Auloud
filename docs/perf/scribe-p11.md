# P11 Scribe workspace and draft performance

Opening Books shows the last validation result when Scribe can match it to
the current bundle. Refreshing the library no longer runs FFprobe.

## Paired measurements

P11 was faster in all five pairs for each task in both sets. Each pair compared
`98a2313` and P11 on the same Windows host, reversing order between pairs.
Times are seconds, rounded to six decimal places. Speedup divides the
baseline median by the P11 median.

### Rerun with the repository benchmark

The [reproduction command](#reproduction-and-checks) produced these
[library](scribe-p11-library-recheck.json) and
[draft](scribe-p11-draft-recheck.jsonl) results during Scribe verification.
Host CPU samples before and after draft processes ranged from 5.4% to 40.2%.

| Task | Baseline median | Baseline range | P11 median | P11 range | Speedup |
| --- | ---: | ---: | ---: | ---: | ---: |
| First library scan in a fresh process | 1.626323 | 1.605706 to 1.740135 | 0.146658 | 0.127761 to 0.355043 | 11.09x |
| Refresh in the same process | 1.533628 | 1.411225 to 1.587107 | 0.051847 | 0.036520 to 0.055257 | 29.58x |
| Draft with model loaded | 3.431860 | 3.215452 to 3.643428 | 1.473409 | 1.402678 to 1.583040 | 2.33x |

### Original measurements

The original [library](scribe-p11-library.json) and
[draft](scribe-p11-draft.jsonl) trials overlapped full Scribe verification
and part of desktop verification. Host CPU samples before and after draft
processes ranged from 10.2% to 47.8%.

| Task | Baseline median | Baseline range | P11 median | P11 range | Speedup |
| --- | ---: | ---: | ---: | ---: | ---: |
| First library scan in a fresh process | 6.588438 | 6.295320 to 9.289633 | 0.972833 | 0.874607 to 1.224252 | 6.77x |
| Refresh in the same process | 5.786221 | 5.154862 to 7.128325 | 0.095103 | 0.074467 to 0.245293 | 60.84x |
| Draft with model loaded | 10.649113 | 10.007553 to 11.598348 | 3.958328 | 3.252979 to 5.034893 | 2.69x |

### What both sets measured

Baseline and P11 timing ranges were disjoint within each set. Across sets,
the original P11 draft range overlaps the rerun baseline from 3.253 to
3.643 seconds. Both revisions ran faster in the rerun. Host load varied,
and the samples cannot establish how much it affected either revision.
Compare ratios only within a set.

The library trials timed `scan_books` on copies
of ten synthetic EPUBs. Each had a 2,000-sentence draft, current summary,
128 cache files totaling 1 MiB, and one rendered chapter. Both sides ran
ten successful probes before timing to prime validation records. The first
scan had cold process caches for source identity and metadata. Disk caches
were uncontrolled. Each baseline scan ran ten probes and read ten scripts.
P11 did neither. Both scans on both revisions returned the same IDs, titles,
chapter counts, sentence counts, bundle counts, and ten valid books.

The draft trials timed `run_draft` in a fresh workspace after loading
`en_core_web_sm`. All ten runs in each set exited successfully
with three chapters, 363 sentences, and 3,006 words. The baseline made 240
individual model calls per draft. P11 sent 192 texts through three
`nlp.pipe()` calls. Pair one includes an untimed repeat on each side, so
its model counters are doubled. Each revision reproduced its own script,
cast, and two reports byte for byte. Across revisions, cast and report
hashes matched, as did the script hash after JSON normalization.

The timings combine all changes and exclude UI startup,
model loading, and explicit validation. They do not isolate individual
optimizations or predict performance on other libraries or dialogue styles.

## What the library can verify

For a bundle under `bundles/`, Scribe saves errors in a sibling file named
`.<bundle>.validation.json` only if the file snapshots match before and after
validation. An empty error list means the bundle passed. The record stays
outside the bundle.

On refresh, Scribe checks the record version, the SHA-256 of `manifest.json`,
and each file's relative path, size, modification time, change stamp, and
file ID. Windows uses the NTFS or ReFS change time when available and hashes
file contents otherwise. Other systems use `st_ctime_ns`. A refresh still
visits each file when checking a saved result.

Missing, malformed, or stale records give `needs_revalidation`. Links,
reparse points, and unreadable files also prevent a match. A matching record
can show either `verified` or `invalid`. See the [Books API](../api.md#3-books)
for books with several bundles.

File metadata can miss changes, and files can change after a check.
The record only informs the display. Explicit Validate, `scribe validate`,
publication, and transfer run full checks. Before Wi-Fi transfer, the desktop
requires a passing result for the selected bundle ID and path.

## Workspace reads

- A single `os.walk` finds EPUB and PDF files. It prunes dot directories
  such as `.scribe`, excluded names, and Windows directory reparse points.
- The helper caches source identity by path, size, and nanosecond modification
  time. It caches title and author by path and source SHA-256.
  A same-size edit with a restored timestamp can leave the display stale
  until eviction or restart. Deletion recomputes the source identity.
- The library reads `draft_meta.json` for the title, author, and counts.
  It checks that the stored source hash yields the workspace book ID.
  It also checks the rules version, summary fields, and script size and
  modification time. If the summary is missing or fails these checks,
  Scribe reads `script.json`. A same-size rewrite that preserves the timestamp
  can leave the summary stale. Full draft operations still load the script.
- Progress reads at most the last 256 KiB of `events.jsonl`. It skips a cut
  first line, malformed JSON, and lines over 64 KiB. A long or incomplete
  final event can leave no usable progress in that window.

## Draft parity

Speaker discovery batches distinct quoted paragraphs per chapter with
`nlp.pipe()`. Attribution batches the distinct narration tags it needs.
It reuses parses within the chapter and evaluates gender context, cue priority,
and dialogue history in quote order. Peak memory can vary with the number
of distinct texts in a chapter.

`script.json` and private `render/text/*.json` use compact, sorted UTF-8 JSON
with a final LF. Compare parsed values against older indented files because
the whitespace changes their bytes. Compare bytes across repeated compact
writes with identical inputs and across attribution paths using the same
serializer. The bundle writer still formats published chapters and manifests
separately. The bundle contract is unchanged.

## Reproduction and checks

Run the [benchmark](../../scribe/dev/bench_p11.py) from the repository root
with Scribe's Python environment, English model, FFmpeg, and FFprobe installed.
Use a fresh baseline directory.

```powershell
New-Item -ItemType Directory -Force logs/p11/baseline
git archive --format=tar --output=logs/p11/scribe-baseline.tar 98a2313 scribe
tar -xf logs/p11/scribe-baseline.tar -C logs/p11/baseline
scribe/.venv/Scripts/python.exe scribe/dev/bench_p11.py logs/p11/baseline/scribe logs/p11/recheck
```

The benchmark writes `library-pairs.json` and `paired-draft.jsonl` to
`logs/p11/recheck`. Compare hashes within a run because regenerated EPUBs
can change the source identity.

`./scripts/verify.ps1 scribe` passed. The wheel included `bundle/verdict.py`.
Pytest passed 1,441 tests and skipped two because the `en_US-lessac-low`
voice and symlink privileges were unavailable. It reported one Starlette
`TestClient` deprecation and four `WinError 6` warnings during child process
cleanup.

`git diff --check` passed. On changed Python files, `ruff check` reported
the same 17 issues as the baseline. `ruff format --check` flagged the same
eight files. New files passed both Ruff checks.

`./scripts/verify.ps1 desktop` passed on retry after Vite exceeded the initial
60-second startup timeout. Svelte reported no errors or warnings. All 66 Node,
19 app Rust, 48 host Rust, and 91 Chromium tests passed.
