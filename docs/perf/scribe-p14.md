# P14 Scribe draft reads for large books

With the [chapter index](https://github.com/Zyxavy/Auloud/issues/80),
Scribe opened the 2,000-chapter draft in a median 0.0394 s, down from
1.5726 s. Peak memory at open fell from 265.8 to 46.8 MiB. Exporting
chapters 201-220 reached the first synthesis call in 0.1329 s, down from
3.9055 s. Total export times overlapped at both book sizes, so the runs
do not establish a change in total export speed.

## Results

All [30 pairs](scribe-p14.jsonl) had matching output summaries. Each cell
shows the median [minimum, maximum] across five runs per mode. The scripts
contained 3,154,856 bytes for 100 chapters and 63,477,158 bytes for 2,000.

| Chapters | Task | Mode | Wall (s) | Peak (MiB) |
| ---: | --- | --- | ---: | ---: |
| 100 | Open | legacy | 0.0920 [0.0896, 0.1000] | 55.9 [55.7, 56.0] |
| 100 | Open | indexed | 0.0172 [0.0161, 0.0175] | 45.1 [45.1, 45.1] |
| 100 | Cast | legacy | 0.5172 [0.4985, 0.6610] | 56.1 [56.0, 56.3] |
| 100 | Cast | indexed | 0.2386 [0.2351, 0.2413] | 45.6 [45.5, 45.7] |
| 100 | Export startup | legacy | 0.2235 [0.2180, 0.2319] | 56.6 [56.4, 56.6] |
| 100 | Export startup | indexed | 0.1021 [0.0968, 0.1048] | 46.9 [46.7, 47.0] |
| 100 | Export total | legacy | 32.9618 [22.9122, 34.6649] | 71.4 [71.1, 71.5] |
| 100 | Export total | indexed | 33.7060 [21.5732, 35.1830] | 65.2 [64.9, 65.3] |
| 2,000 | Open | legacy | 1.5726 [1.5433, 1.7255] | 265.8 [265.6, 265.9] |
| 2,000 | Open | indexed | 0.0394 [0.0380, 0.0739] | 46.8 [46.7, 46.9] |
| 2,000 | Cast | legacy | 9.9116 [9.6617, 10.2299] | 266.8 [266.6, 266.8] |
| 2,000 | Cast | indexed | 4.3829 [4.2733, 4.4486] | 53.9 [53.5, 54.0] |
| 2,000 | Export startup | legacy | 3.9055 [3.8493, 4.2009] | 272.5 [272.4, 272.6] |
| 2,000 | Export startup | indexed | 0.1329 [0.1304, 0.1341] | 48.2 [48.0, 48.3] |
| 2,000 | Export total | legacy | 43.5609 [35.0797, 44.7813] | 342.5 [342.3, 342.6] |
| 2,000 | Export total | indexed | 40.3554 [36.8940, 40.9187] | 129.7 [99.0, 130.0] |

## What the index changes

[The draft writer](../../scribe/draft_store.py) keeps every chapter in
`script.json`. It records each chapter's byte offset, length, checksum, title,
sentence counts, character count, and page range in `script_meta.json`.
The [P11](scribe-p11.md) file `draft_meta.json` still holds the book summary
for workspace refresh.

Book detail can list chapters without decoding their sentences. Quote review
can skip chapters that contain only narration. A range build can seek to the
selected chapters. Each lookup reopens the file so an idle reader does not
hold it open during a Windows draft replacement.

This layout keeps one copy of the text and avoids a separate file per chapter.
The writer pays for the summaries and checksums. Readers still load an index
that grows with chapter count, and repeated lookups repeat the read and
checksum. Quote review can still read every chapter in a dialogue-heavy book.

Older Scribe versions can read the complete `script.json` and ignore the
index. New readers parse the full script if the index is absent, stale, or
fails validation. Opening a legacy draft requires no conversion. The writer
replaces the script before the index, so an interruption between replacements
leaves a readable script. If the file changes during an indexed read or a
selected chapter fails its checksum, the reader raises an error. The index
stays in the work directory. The Player bundle format does not change.

## Paired comparison

[The benchmark](../../scribe/dev/bench_p14_draft.py) generates two EPUBs
and matching drafts with 100 and 2,000 chapters. Each chapter contains 20
paragraphs of six sentences each. Chapters 1, 11, 21, and so on contain 40
quotes each, split evenly between Alice and Bob.

Each pair uses the same script and code. Legacy hides `script_meta.json`.
Indexed restores it. The benchmark resets the cast before each run and
removes export outputs and new work files after each export. It alternates
which mode runs first across five pairs per task and book size.

| Task | Timed work | Checks |
| --- | --- | --- |
| Open | Call `get_book_detail`. | Compare chapter details and verify chapter and sentence totals. |
| Cast | Read the cast, change Alice's voice, calculate impact, save with an edit check, reload, and read quotes. | Verify the saved cast and affected chapters and counts. Compare impact and quote payloads. |
| Export startup | Start `run_build` and reach the first synthesis call. | Measure within the same export as the total. |
| Export total | Build and validate chapters 41-60 or 201-220 with strict mode and real ffmpeg. | Require 20 rendered chapters in source order, 2,400 synthesis calls, no failures, and no omissions. Compare chapter JSON and manifest voices. |

Each operation runs in a fresh Python process. Wall time excludes imports,
fixture creation, and index construction. Peak resident memory includes
imports and excludes child processes such as ffmpeg. Startup peak covers
the process through the first synthesis call.

The OS file cache stays warm. These measurements cover Python helper calls,
excluding desktop startup, HTTP, and screen rendering. Synthetic 200 ms tones
replace speech inference. Export totals include encoding and validation, so
use startup to assess the wait before synthesis. This comparison cannot
predict production voice throughput or the cost of drafting a new book.

## Reproduce

Run in `scribe/` with uv, ffmpeg, and ffprobe on PATH. Choose an unused
output path. The benchmark creates the file exclusively.

```powershell
uv run --locked --extra ui python dev/bench_p14_draft.py --out "$env:TEMP\p14.jsonl"
```

The full run writes 30 JSON lines. Each line contains one pair with matching
summaries. Group by `chapters`, `task`, and mode. Use `wall_s` and
`peak_bytes` for each task and `startup_s` and `startup_peak_bytes` for
export startup. Divide bytes by 1,048,576 for MiB. For a shorter check,
append `--smoke` to run one pair per task on the 100-chapter book.

## Verification

Scribe built the wheel and passed Ruff on 229 files. The two test runs
passed 707 and 846 tests. Three tests skipped because two needed symlink
privileges and one needed a Piper model. Desktop verification found no
Svelte errors or warnings. Node passed 66 tests and Rust passed 67.
All 91 Chromium tests passed after a retry for resource contention.
