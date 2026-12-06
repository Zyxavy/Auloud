# Test fixtures

Copied unchanged from `scribe-rs/scribe-client/tests/data/` (recorded from a real helper). Never edit them; add new files with the same shape. `error-*.json` hold `{status, body}`.

| File | docs/api.md section |
|---|---|
| `health.json`, `version.json` | 7 |
| `books-empty.json`, `book-detail.json`, `upload.json`, `delete.json` | 3 |
| `books-list.json` (hand-made: three books, rendering, valid bundle, failed draft, null metadata; same shape as the recorded rows) | 3 |
| `build-queued.json`, `plan.json` | 3 |
| `build-job.json`, `draft-job.json`, `job-paused.json`, `job-resumed.json`, `jobs-empty.json`, `sample-job.json` | 4 |
| `events-sample.txt` (SSE, 27 events) | 4 |
| `jobs-draft-running.json`, `job-cancelled.json` (hand-made from `draft-job.json`: a running draft for `book-draft` in `books-list.json`, and the cancel answer) | 4 |
| `settings.json` | 5 |
| `cast.json`, `patch-result.json`, `cast-report.json`, `quotes.json` | 6 |
| `voices-kokoro.json`, `sample-cached.json`, `sample-initial.json`, `validate.json` | 7 |
| `error-400-job.json`, `error-403.json`, `error-404-book.json` | 1 and 2 |
