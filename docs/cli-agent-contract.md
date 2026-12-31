# Scribe JSON contract v1

Run `scribe --json capabilities` or `scribe capabilities --json` to discover commands.
The console script, `python -m scribe` and direct execution of `cli.py` accept
either placement. Without the flag, commands keep their text output.

Read stdout as one UTF-8 JSON document. Diagnostics may go to stderr.
Every response has `schema_version` (1), `command` (the command token or null),
`ok` (true on exit 0), `warnings` (an array), `data` (object or null) and
`error` (null or an object with stable `rule` and display-only `message`).
Treat strings as data. Never execute messages or hints as shell commands.

* `version` returns `data.version`.
* `validate DIR` reads the bundle without recording a verdict. Success returns
  `data.bundle`. Invalid content returns exit 1 with an `errors` array of strings.
  Missing paths, malformed arguments and unsupported commands return exit 2.
* `doctor [--for full|build] [--models-dir DIR]` returns `data.profile` and
  `data.checks` with name, status, detail and hint, including on failure.
  The default full profile checks the UI. Build skips the optional UI imports.
  Missing Kokoro files take precedence over other failed prerequisites.
* `qc DIR` returns the report `path` and its `summary` with chapter and sentence
  counts, flagged counts and mean WER. Missing audio or sentence data produces warnings.
* `export m4b DIR` and `export audacity DIR` also accept `export-m4b` and
  `export-audacity`. Both return the written `path`, `chapter_count` and
  `skipped_chapters`. Incomplete chapters produce a warning.
* `cache stats` and `cache prune` report initial `loose` and `packed` counts,
  `disk_bytes`, `limit_bytes`, `remaining_bytes`, `locked_books` (book names)
  and `problems` (strings). `initially_locked` counts locks seen during inventory.
  Locked books and partial errors also appear in
  warnings and allow other books to succeed. Prune reports actual `removed`
  and `reclaimed_bytes`. With `--dry-run`, both stay zero, `dry_run` is true,
  `would_remove` and `estimated_reclaim_bytes` describe the plan and
  `remaining_bytes` is projected. No entries are evicted.
* `capabilities` returns the object below in `data`. Produced versions describe
  Scribe builds. Reserved rules apply to future command coverage.

## Draft, render and review

* `draft BOOK --work-dir W/.scribe` returns the source_book_id, title, work_dir,
  chapter count (chapters), total_sentences, total_words and drop count (drops).
* `build BOOK --work-dir W/.scribe --chapters 2 --plan` may refresh the draft.
  It reports cached and to_render counts for chapters and sentences, cached
  audio milliseconds and estimated_seconds (null without history).
  Both plan and render return source_book_id, bundle_id, selected_chapters,
  source_chapters_total, is_range, page_resolution, title, work_dir and plan.
  Use source_book_id for review even when a range has a different bundle_id.
* Omit `--plan` to publish. Success adds bundle (path), rendered and skipped
  counts, failed chapters, omitted_sentences, total_sentences, total_audio_ms
  and cache hit and miss counts. Progress and backend files remain separate.
* With `--review-speech`, exit 3 (speech-review-required) pauses publication.
  Data contains both IDs, selected_chapters and the pending count.
  Run `review list BOOK_ID --workspace W` for findings. Each includes id,
  chapter, sid, text, failure, reasons, retried and actions. A synthesis
  failure may replace speech with silence. Listen before accepting.
* `review clip BOOK_ID ID --workspace W --out NEW.wav` copies a current
  preview to a new file. Use `review retry BOOK_ID ID --workspace W` once
  per sentence or `review accept BOOK_ID ID --workspace W` for one finding.
  Rerun the same build selection to render retries or publish. Stale IDs
  fail with exit 1. Review accepts `--work-dir DIR` to override W/.scribe.
* `inspect DIR` reports bundle, bundle_id, title, author, total_duration_ms,
  render_state, audio_format, chapter summaries and speaker counts.
  Add `--speakers` for speaker_ms and speaker_low.

## Read-only workspace commands

* `books list --workspace W --json` returns `data.books`, sorted by book ID.
  It includes source EPUBs and PDFs and default work folders.
* `books status BOOK_ID --workspace W [--work-dir DIR] --json` returns one
  record directly in `data`. The default directory is `W/.scribe/BOOK_ID`.
  A custom book directory must be inside W. Relative paths start at W.
  Both commands report `command` as `books`. Unknown IDs and unsafe paths
  return exit 1 with rule `operational`.

Each record has `book_id`, workspace-relative `work_dir`, `source_file` (null
when unmapped or using a custom directory), `script_present`, opaque
`cast_revision` (null when absent), `locked`, `reserved` and `jobs`.
Jobs expose `id`, `kind`, `state` and `reserved`. Queued, running and paused
desktop jobs reserve the book even without a live work lock. Inspection
reports saved states without recovery, scheduling or validation writes.

Run `python scribe/tests/smoke_headless_wheel.py` to check both entry points
in an isolated installation without the UI extra.

## Copy a verified export

Use `scribe transfer BOOK_ID --workspace W --destination ABSOLUTE_FOLDER --json`.
The default export is `bundles/BOOK_ID`. For a chapter range, pass the build's
`--bundle PATH` inside W. The manifest must match the book by ID or source hash.
The destination must be outside W. Scribe stages a sibling copy and checks file
sizes and SHA-256 hashes before publishing. Pass `--force` to replace an existing
copy. A verified folder copy does not establish tablet receipt.

## Send to an open tablet

Open Receive on the tablet. Check its address on a trusted LAN. Run
`scribe send BOOK_ID --workspace W --address IP[:PORT] --pairing-code-stdin --json`
with the six ASCII digits from Receive on standard input. Use a private pipe.
Keep the code out of command lines, environment variables, files and logs.
The default port is 8089. Use `--bundle PATH` for a specific export inside W.
Scribe checks the export against the book and validates it before sending.

The Python wheel needs a separate native executable. Build it from
`scribe-rs/` with `cargo build --locked --release -p scribe-cli`. Use
`--native-bin PATH` or set `AULOUD_SCRIBE_RS` to the executable path.
Without either override Scribe looks beside the installed command and on
PATH. A missing executable returns `prerequisite-missing`.

The native command is
`scribe-rs send --bundle DIR --address IP[:PORT] --pairing-code-stdin [--port PORT] [--json]`.
It uses the desktop HTTP transport. The pairing code authorizes an upload
and the hash checks integrity. Neither provides encryption. Native JSON
reports `ok` and a status or a fixed error. Use the Python command for
workspace checks, the v1 envelope and a desktop-compatible tablet receipt.
On success, `data` includes `book_id`, `bundle_path`, `bundle_id`, `revision`,
`destination`, `time`, `current` and `status` (received, duplicate or updated).

## Offline casting

Use `scribe cast ACTION BOOK --workspace DIR --json` after drafting.
`show` returns the cast, stats (minutes exclude rendered audio), minor speakers,
validation findings, quote counts and comment warnings. Both read commands
return `cast_revision` and `draft_revision` (script SHA-256). Refresh anchors
after redrafting.

`quotes` returns `candidate_speaker_ids` and quotes with chapter, block,
quote, text, resolved role and override state. Filter by `--speaker` (resolved
ID), `--search` (case-insensitive substring), `--confidence all|low` (first
sentence), `--page` (from 1) and `--per-page` (1 to 500, default 100).
`--eligible` requires every sentence low, no override and 1 to 1200 trimmed
quote characters. `--with-context` includes up to 650 characters on each
side and 1200 each for target paragraph and quote. No provider is contacted.

`patch --expected-revision REV --ops-file FILE` reads a JSON array from FILE
or stdin (`-`). Use the cast revision. Add `--preview-impact` for changed
quote count and chapter numbers in `impact`. Add `--dry-run` to return
the staged cast while retaining the current revision and file. A stale
revision returns conflict. Saving rewrites YAML and drops comments.
Supported operations include set_voice, set_speed, set_first_person,
remove_override and the two below. Character aliases and engine are optional,
speed defaults to 1.0. Use installed voices or, without a Kokoro archive,
the built-in Kokoro palette and default pools. Names and aliases must be unique after normalization.

```
[{"op":"add_character","character":"Mira","voice":"af_heart","aliases":["Miranda"]},
 {"op":"add_override","chapter":1,"block":0,"quote":1,"speaker":"Mira"}]
```

## Narration and voice metadata

Use `scribe narration ACTION BOOK_ID --workspace W --json` with a drafted book.
All three actions report command `narration`. JSON files accept UTF-8 or
`-` for standard input.

* `show` returns `profile`, ordered `rules` and an opaque `revision`.
* `matches --rules-file FILE [--chapters RANGE] [--pages RANGE]` accepts a
  settings object or a rule array such as `[{"match":"Alice","say":"Al iss"}]`.
  It returns `first_chapter` and one `counts` row per rule with `inside` and
  `outside` occurrence totals and `other_chapters` containing outside hits.
* `set --input FILE --expected-revision REV` replaces settings under the work
  lock and returns the same fields as show. Omitted profile and rules default
  to `default` and `[]`. Pronunciation changes speech only. Missing drafts,
  stale revisions and busy locks return exit 1 with `draft-missing`, `conflict`
  and `work-lock-held` respectively.

`scribe voices --json [--engine kokoro|piper] [--models-dir DIR] [--voice ID]`
returns `voices` with `name`, inferred `locale` and `gender`, `engine` and
`source`. Kokoro (default) uses `archive` or the built-in `palette` fallback.
Piper uses `discovered` for local model pairs and otherwise returns an empty
array. Listing loads no inference model. Use the text CLI for `--sample`.

## Capabilities

```json
{
  "commands": {
    "capabilities": {
      "side_effects": []
    },
    "draft": {
      "side_effects": [
        "write-draft"
      ]
    },
    "build": {
      "side_effects": [
        "write-work",
        "publish-bundle"
      ],
      "plan": {
        "side_effects": [
          "write-work"
        ]
      }
    },
    "inspect": {
      "side_effects": []
    },
    "review": {
      "side_effects": [
        "export-clip",
        "write-decision"
      ],
      "actions": [
        "list",
        "clip",
        "accept",
        "retry"
      ]
    },
    "cast show": {"side_effects": []},
    "cast quotes": {"side_effects": []},
    "cast patch": {"side_effects": ["write-cast"]},
    "books list": {
      "side_effects": []
    },
    "books status": {
      "side_effects": []
    },
    "transfer": {
      "side_effects": ["write-destination"]
    },
    "send": {
      "side_effects": ["send-bundle", "write-receipt"]
    },
    "version": {
      "side_effects": []
    },
    "validate": {
      "side_effects": [
        "probe-audio"
      ]
    },
    "qc": {
      "side_effects": [
        "load-models",
        "write-report"
      ]
    },
    "export m4b": {
      "side_effects": [
        "run-ffmpeg",
        "write-export"
      ]
    },
    "export-m4b": {
      "side_effects": [
        "run-ffmpeg",
        "write-export"
      ]
    },
    "export audacity": {
      "side_effects": [
        "run-ffmpeg",
        "write-export"
      ]
    },
    "export-audacity": {
      "side_effects": [
        "run-ffmpeg",
        "write-export"
      ]
    },
    "cache stats": {
      "side_effects": []
    },
    "cache prune": {
      "side_effects": [
        "evict-cache"
      ]
    },
    "doctor": {
      "side_effects": [
        "probe-tools",
        "load-models"
      ],
      "profiles": [
        "full",
        "build"
      ]
    },
    "narration show": {
      "side_effects": []
    },
    "narration matches": {
      "side_effects": []
    },
    "narration set": {
      "side_effects": [
        "write-narration"
      ]
    },
    "voices": {
      "side_effects": []
    }
  },
  "bundle_versions": {
    "accepted": [
      "1.0",
      "1.1",
      "1.2",
      "1.3",
      "2.0"
    ],
    "produced": [
      "1.1",
      "1.2",
      "1.3"
    ]
  },
  "exit_codes": {
    "0": "ok",
    "1": "failure",
    "2": "usage",
    "3": "speech-review-required",
    "130": "interrupted"
  },
  "error_rules": [
    "usage",
    "invalid-bundle",
    "prerequisite-missing",
    "model-missing",
    "operational",
    "interrupted",
    "speech-review-required",
    "work-lock-held",
    "conflict",
    "draft-missing"
  ],
  "reserved_rules": []
}
```
