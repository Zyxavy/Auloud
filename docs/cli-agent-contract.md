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
    "books list": {
      "side_effects": []
    },
    "books status": {
      "side_effects": []
    },
    "transfer": {
      "side_effects": ["write-destination"]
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
    "speech-review-required"
  ],
  "reserved_rules": [
    "work-lock-held",
    "conflict",
    "draft-missing"
  ]
}
```
