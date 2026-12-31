# Auloud Helper API Contract (v1)

The contract between the Python Scribe helper and the native Rust UI (Slice 16).
Written from `scribe/ui/` code; the `scribe-client` crate (API2) is its
executable companion: if a recorded-response test disagrees with this doc,
one of the two is wrong (contract-first rule, Slice16 decision 1).

## 1. Connection

- Transport: HTTP on `127.0.0.1` only. The helper takes no `--host` flag and
  refuses anything but loopback (`ui/server.py`). Random port (`--port 0`
  means OS-assigned); the UI learns it from the ready line, never by scanning.
- Ready line: the helper prints exactly one JSON line on stdout once it serves:
  `{"ready": true, "port": <picked>, "versions": {"api": 1, "scribe": "0.1.0",
  "spec": ["1.0", "1.1", "1.2", "2.0"]}}` (keys sorted; scribe/spec values
  follow the installed code). The ready line means "starting"; `/api/health`
  is truth. The parent retries it (Slice 16 owns the parent side).
- Version pin: the client speaks one `api` version (today `1`) and checks it on
  the ready line and `GET /api/version`. A helper version it does not know
  fails loudly with the upgrade message, never silently.
- Token: per-run secret from `AULOUD_HELPER_TOKEN`, sent as
  `X-Auloud-Token` on every request in helper mode (GET included). Wrong or
  missing token: `403 {"detail": "forbidden"}`. The token is never logged,
  never echoed, never passed on the command line.
- Host check runs before auth: only `127.0.0.1` / `localhost` with an optional
  `:port` (case-insensitive; first entry of a comma list). Anything else,
  including `127.0.0.1.evil.com`, IPv6 literals, or a missing header:
  `421 {"detail": "misdirected host"}`. The Host value is never echoed.
- Auto docs (`/docs`, `/redoc`, `/openapi.json`) are disabled; this file is
  the API reference.
- CORS (V4-TauriShell): the Tauri frontend is served from the app's own origin, so its calls to
  `http://127.0.0.1:<port>` are cross-origin. Every call carries the
  `X-Auloud-Token` header, so the browser sends a preflight first. Without
  CORS headers every call fails.
  - Allowed origins are a fixed list in `ui/security.py`: the Tauri app
    origins `http://tauri.localhost` (Windows) and `tauri://localhost`
    (Linux and macOS). TS0 confirms both strings against the Tauri 2 docs
    before any code. Never `*`, never a pattern.
  - Dev only: `scribe helper --dev-origin http://localhost:<port>` adds one
    more allowed origin (the Vite dev server, `http://localhost:1420`). The flag accepts only
    `http://localhost:<port>` or `http://127.0.0.1:<port>`; anything else
    exits with a usage error. The packaged release never passes it; debug
    builds of the Tauri shell pass it through the `AULOUD_DEV_ORIGIN` env var.
  - Preflight: `OPTIONS` on any `/api/` path with an allowed `Origin` and an
    `Access-Control-Request-Method` header returns `204` with
    `Access-Control-Allow-Origin: <that exact origin>`,
    `Access-Control-Allow-Methods: GET, POST, PUT, PATCH, DELETE`,
    `Access-Control-Allow-Headers: X-Auloud-Token, Content-Type, Last-Event-ID`,
    `Access-Control-Max-Age: 600` and `Vary: Origin`. A preflight needs no
    token (browsers never send custom headers on it). The Host check still runs
    first, exactly as for every other request.
  - Actual requests from an allowed origin get
    `Access-Control-Allow-Origin: <that exact origin>` and `Vary: Origin` on
    every response, errors included (otherwise the frontend cannot read the
    `{file, rule, message}` envelope). No `Access-Control-Allow-Credentials`:
    the API uses no cookies.
  - A request with a disallowed or missing `Origin` gets no CORS headers and is
    otherwise handled exactly as today (the token rule is unchanged). A
    preflight from a disallowed origin returns `403 {"detail": "forbidden"}`.
  - SSE and audio: `EventSource` and `<audio src>` cannot send the token
    header. The frontend reads `GET /api/jobs/{id}/events` with `fetch` and a
    stream reader, and plays `GET /api/voices/{name}.wav` from a fetched blob.
    No query-string token is added: tokens never go in URLs.
- `GET /` serves the legacy web skeleton (HTML with the per-run token
  embedded); the native UI does not use it.

## 2. Conventions

- Success is `200` unless a route says `202` (a job was queued; poll it).
- App errors are `{file, rule, message}` where message usually repeats
  `file: rule: detail`. Framework 404/405 on unknown routes keep
  `{"detail": ...}`, not the envelope. Malformed bodies give
  `400 {file: "request", rule: "bad-request", ...}`, never bare 422.
  Unexpected failures give `500 {file: "server", rule: "internal", ...}`
  truncated to 300 chars with no traceback.
- `book_id` is a UUIDv5 hex of the source bytes; path ids must match
  `[A-Za-z0-9][A-Za-z0-9._-]*` (else `400 path-traversal`).
- `job_id` must match `^[A-Za-z0-9_-]{1,64}$` (else `400 bad-job-id`).
- Job states: `queued | running | paused | done | failed | cancelled |
  interrupted` (`interrupted` = was running at helper restart with a dead
  pid). Terminal: `done | failed | cancelled`. Kinds: `build | draft |
  voices-sample | transfer`. One global FIFO (one `running` at a time); one
  render per book (a second build/draft on a busy book is `409
  work-lock-held`); voices/transfer jobs take no book lock.
- Every job response carries the public shape: `{id, book_id, kind, state,
  created, updated, pid, exit, summary: {cached, rendered, audio_ms, wall_s},
  error: {file, rule, message} | null, chapters, pages, device, render_backend, source_file,
  voices, engine, engine_version, text_hash, bundle, destination,
  dest_bundle, bundle_id, bundle_revision, bytes_total, bytes_copied, verification}`.
- Completed builds carry the published `bundle_id` and `bundle_revision` from
  the worker's `build_done` event. Older jobs can lack either value. Only open
  Send automatically when a fresh validation matches both fields and the
  book has no pending speech findings.
- Build jobs report `render_backend` as `{engine, workers, threads, reason}`.
  The engine is `rust` or `python`. Counts describe the selected workers and
  threads per worker. A fully cached run can skip launching workers.
  Automatic fallback replaces the selection with the Python counts and the
  reason. The field is null before selection, on older jobs and for other job kinds.
- Book draft status (`drafting | done | failed | cancelled | none`) is scan
  state, not job state; `drafting` covers queued/running/paused/interrupted
  draft jobs.
- Range strings (`chapters`/`pages`) are validated by the build planner:
  `bad-range`, `chapters-pages-exclusive` (both together), `pages-need-pdf`,
  `pages-no-cover`. `device` is `auto | cpu | cuda` (default `auto`).
- Settings persist in `<workspace>/.scribe-ui-settings.json`
  (`{keep_awake: bool default true, device: "auto"}`).
- The UI v1 subset is sections 3-7 except transfer/open-folder/drives, which
  are documented here but owned by later slices.

## 3. Books

- `GET /api/books` -> `200 {books: [{id, title, author (string|null: no
  readable metadata), source_file (string|null), source_type
  (epub|pdf|null), chapters, sentences, drafted, cast_edited,
  rendering, rendering_percent: 0-100|null, draft_status, bundles, valid, validation_status,
  on_tablet, transfer}]}`, sorted by title.
- `GET /api/books/{book_id}` -> full detail: identity (`author`,
  `source_file`, `source_sha256` are null until mapped; `cast_edited`
  flags a `cast.yaml` newer than the script), `chapters: [{index,
  title, sentences, est_seconds}]`, `cast` summary, `bundles: [{id, path,
  chapters, duration_ms, valid, validation_status, errors}]`, `valid`,
  `validation_status`, `validation`, `on_tablet`,
  transfer record. `400 path-traversal` on a bad id; `404 book-not-found`.
  The `speech_review` array lists pending findings for the latest selection.
  Each row includes `id`, `request`, source `chapter`, `sid`, `text`, `reasons`,
  `failure` (known synthesis failure) and `retried`.
  Both GET routes use cached checks. A bundle's `validation_status` is
  `verified`, `invalid`, or `needs_revalidation` when a current verdict
  is unavailable. Only verified bundles have `valid: true`. A book has
  `valid: true` if any bundle is verified. Its status is `none` without
  bundles, `needs_revalidation` if any bundle needs checking, otherwise
  `verified` if any passed or `invalid` if all failed.
- `POST /api/books/{book_id}/speech/{identity}/{action}` requires the token.
  Use the finding's `id` as `identity`. `listen` returns a private mono WAV.
  `accept` records the current take and `retry` queues one replacement.
  Both return the remaining findings. A stale finding or second retry gives
  `409 speech-review`. A build paused with exit 3 resumes with the same
  selection after review. A replacement can itself need acceptance.
- `POST /api/books/upload` (token required; multipart field `file`, `.epub`
  or `.pdf` only, 100 MiB cap) -> `202 {book_id, filename,
  status: "drafting", job_id}` (queues a draft job on the FIFO).
  `400 bad-extension | path-traversal | empty-file | draft-failed`,
  `409 name-taken` past 1000 copies, `413 too-large`.
- `GET /api/books/{book_id}/narration` returns `{profile, rules, revision}`.
  Profiles are `default`, `natural`, `dramatic` and `fast`. Each rule has
  `match` and `say` strings. `PUT` the edited object with its current revision
  to save. A stale revision or book lock gives 409. The response includes
  the new revision. All writes and previews require the token.
- `POST /api/books/{book_id}/narration/matches` takes `profile`, `rules` and
  optional `chapters` or `pages`. The result includes `first_chapter` and
  `counts` in rule order with `inside`, `outside` and `other_chapters`.
- `POST /api/books/{book_id}/narration/preview` takes the same fields plus
  optional source `chapter` (first selected), `sid` (1) and `count` (4).
  Returns a private WAV for up to eight sentences and 1,200 characters.
  Neither preview nor counting saves edits.
- `GET /api/jobs/{job_id}/chapters` returns `{chapters: [{chapter, state}]}` in
  playback order. Source chapters are `pending`, `rendering`, `ready` or `failed`.
  The list is empty before initialization, after cancellation or after a recast.
- `POST /api/jobs/{job_id}/chapters/{chapter}/listen` requires a token.
  Returns `audio/mpeg` with `Cache-Control: no-store` for a ready source chapter.
  Unavailable, changed and unselected chapters return `409 not-ready`.
- `POST /api/books/{book_id}/build` (token required; optional JSON
  `{chapters?, pages?, device?, render_speed?}`, present fields must be
  strings) -> `202 {job_id, book_id, state}`. `render_speed` is
  `slow|balanced|fast` and paces the build's parallel chapter workers;
  missing means `balanced` (the CLI default), and an unknown tier is
  `400 bad-speed`. `409 work-lock-held` when the book is busy;
  `404 book-not-found`.
  Optional `mode` accepts `throughput` (default), `listen` or `continue`.
  Only `continue` uses the optional integer `position` (source chapter).
  The job keeps both values on resume. Planning and bundle order are unchanged.
  Optional `codec` accepts `mp3` (default) or `opus` (32 kbps). Independent
  `omit_source` is a boolean, default false. Either non-default choice requires
  Player support for version 1.3. Omitting the ebook disables Original views
  and source verification. Only MP3 jobs provide live chapter previews.
  Speech review applies to both formats. Jobs retain both options on resume.
- `DELETE /api/books/{book_id}` (token required; cancels live jobs first,
  then removes sources, work dir, bundles, job dirs, transfer record, and
  the in-memory draft entry) -> `200 {book_id, removed}`. `400
  path-traversal` on a bad id; `404 book-not-found` when nothing matched.
- `POST /api/books/{book_id}/plan` (token required; same `chapters`/`pages` and `codec`
  selection fields, and any `device`/`render_speed` is ignored: the estimate
  does not depend on the tier; pure, no lock, no writes) -> `200` preflight `{book_id (range-aware id when
  chapters/pages select a range, else the book id), title,
  source_chapters_total: int, selected_chapters: [int], cached_chapters: int,
  to_render_chapters: int, cached_sentences: int, to_render_sentences: int,
  estimated_seconds: float|null, rtf_used: float|null, page_resolution: str,
  is_range: bool, message}`. `500 plan-failed` on engine failure.

## 4. Jobs

- `GET /api/jobs` -> `200 {jobs: [...]}` newest first.
- `GET /api/jobs/{job_id}` -> the public shape. `400 bad-job-id`,
  `404 job-not-found`.
- `POST /api/jobs/{job_id}/pause` (token required; graceful stop at a
  sentence boundary, cache kept) -> current shape (`paused`, or still
  `running` if the child has not exited yet). `409 bad-state` unless
  running; voices/transfer cannot pause.
- `POST /api/jobs/{job_id}/resume` (token required; new process, cache
  reused) -> shape (`queued`/`running`). `409 bad-state` unless resumable;
  `409 work-lock-held` if another run holds the book.
- `POST /api/jobs/{job_id}/cancel` (token required; running builds are
  terminated and torn chapter files deleted; drafts record failure; transfers
  delete the partial copy) -> shape (`cancelled`). `409 bad-state` on
  terminal jobs.
- `GET /api/jobs/{job_id}/events` (SSE; token rule follows app mode):
  `200 text/event-stream`, headers `Cache-Control: no-cache`,
  `X-Accel-Buffering: no`, `Connection: keep-alive`. Immediate `: ping`
  comment, then one per 15 s idle. Each new valid-JSON line of the job's
  `events.jsonl` replays as `id: <1-based line>\ndata: <line>` (blank/torn
  lines skipped; torn tails retried every 0.5 s). Resume with `Last-Event-ID`
  header or `?lastEventId=` (unparsable/negative reads as 0). The stream ends
  after a final drain once the job is done/failed/cancelled/paused/
  interrupted. Event bodies carry `{event, chapter, sid, cached, rendered,
  audio_ms, wall_s}` plus phase markers (`draft_start`, `draft_done`,
  `draft_failed` with the error shape, `build_done`). `400 bad-job-id` /
  `404 job-not-found` come back as JSON, not SSE. A build renders chapters in
  parallel (`--render-speed`), so events arrive in completion order: `chapter`
  numbers can go up and down, the cumulative `cached`/`rendered`/`audio_ms`
  totals only ever grow, and a chapter's own events stay in order. Key jobs
  and progress by chapter number, never by arrival order.
- `gpu-setup` jobs have `book_id: null` and join the same FIFO. They emit
  `gpu_download`, `gpu_install`, `gpu_done {restart_required: true}` and
  `gpu_failed {error}`. Cancel stops pip and clears its partial directory.
  Pause and resume return `409 bad-state`. To retry, start setup again.

## 5. Settings

- `GET /api/settings` -> `200 {keep_awake, device}`.
- `PUT /api/settings` (token required; `{keep_awake?: bool, device?}`;
  at least one known field; unmentioned fields keep stored values; device
  validated live) -> persisted `200 {keep_awake, device}`.
  `400 bad-request` (no known field / non-bool flag),
  `400 bad-device | cuda-unavailable`.

## 6. Cast and quotes

- `GET /api/books/{book_id}/cast` -> `200 {book_id, mtime (conflict guard),
  has_comments, cast, first_person, stats: [{character, kind:
  narrator|character|generic, voice, speed, lines, minutes, low}],
  minor: [...] (surfaces with at most 3 lines), quotes_total,
  low_confidence_total, has_audio, impact_preview, validation}` plus `comment_warning` when
  the file has `#` comments. `404 cast-not-found` (draft first).
- `PUT /api/books/{book_id}/cast` (token required; `{cast (required dict),
  expected_mtime (required number)}`; full replace, validated verbatim) ->
  cast payload plus `{affected: {quotes, chapters}, saved_comments}`.
  `409 {rule: "conflict", current_mtime, cast}` on a stale mtime.
  Both PUT and PATCH return `409 work-lock-held` for a locked book or a
  queued, running or paused desktop job. Saved keyed overrides must refer
  to quotes in the current draft. Invalid keys return 400.
- When `impact_preview` is true, send the same authenticated PATCH to
  `/api/books/{book_id}/cast?preview=true` to review the edit without saving.
  The response includes `quotes`, source `chapters`, changed `sentences`,
  distinct uncached speech `requests` and `estimated_seconds` across those
  chapters. Request counts need model metadata. Time estimates also need
  prior render timings. Unavailable estimates are null. A stale timestamp
  returns `409 conflict`. Send the original PATCH without the query to save.
- `PATCH /api/books/{book_id}/cast` (token required; `{ops: [...] (required
  non-empty), expected_mtime}`; all ops validate before any write):
  `set_voice {character, voice, engine?}`, `set_speed {character, speed > 0}`,
  `set_first_person {value}`, `add_override {chapter, block, quote, speaker}
  | {match (regex), speaker}`, `remove_override {index} | {chapter, block,
  quote} | {match}` -> cast payload plus `{affected, applied}`. First error
  wins (`404` for `cast-not-found`, `409` for conflict or lock, otherwise `400`).
  Reassigning a quote replaces its existing keyed override. Regex overrides
  retain their order and apply when the keyed override is cleared.
- `GET /api/books/{book_id}/cast/report` -> `200 {book_id, mtime,
  markdown (raw cast_report.md), html (escaped), low_confidence: [{chapter,
  block, quote, text, speaker, confidence}]}`. `404 report-not-found`.
- `GET /api/books/{book_id}/quotes?confidence=all|low&page=&per_page=`
  (defaults `all`, 1, 100; per_page 1-500) -> paged reading-order
  `200 {book_id, total, page, per_page, confidence, quotes: [{chapter, block,
  quote, text, speaker, confidence, rule, resolved}]}`.
  `resolved` is the first sentence’s resolved role. Mixed-role quotes also
  include `resolved_roles` in first-use order. `affected.quotes` after a cast
  edit counts quotes with a changed sentence role, voice, engine or speed.
  `affected.chapters` lists the sorted source chapter numbers with any
  such change, including narration.
  `404 draft-missing` without a script.
  Optional `search` matches a case-insensitive substring of the quote.
  Optional `speaker` matches any resolved role in the quote. The helper
  applies both filters before pagination. Each quote includes `overridden`,
  true if a keyed or regex override matches any of its sentences.
- `POST /api/books/{book_id}/quotes/{chapter}/{block}/{quote}/suggest`
  (token required, `{model, expected_mtime, text}`) requests one experimental
  speaker suggestion. Use the current cast's `mtime` and the quote's displayed
  `text`. Only an unedited, low-confidence quote is eligible. The helper
  checks for a locally installed Ollama model with cloud disabled before
  sending the quote, bounded paragraph context and cast names to loopback.
  It returns `200 {suggested_speaker, evidence, elapsed_ms}`. A null speaker
  means the model abstained or nearby narration lacked a matching name.
  `evidence` is the matched name or alias, or null. An explicit acceptance
  sends the usual `add_override` PATCH with the original cast timestamp.
  Cancelling discards the reply. An in-flight local request can finish.
  No suggestion request writes files.
  Errors include `400 bad-request | suggestion-unavailable`,
  `404 draft-missing | cast-not-found`, and `409 conflict | suggestion-busy`.
- `GET /api/books/{book_id}/quotes/{chapter}/{block}/{quote}/scene` ->
  `200 {title, mtime, lines: [{text, speaker, selected}]}`. Returns the
  selected quote with nearby sentences in reading order, up to eight
  sentences and 1,200 characters. `speaker` is the resolved cast role.
  `404 draft-missing | cast-not-found | quote-not-found`.
- `POST` to the same scene route (token required; `{expected_mtime}` from
  GET) -> `200 audio/wav`. Synthesizes the passage on CPU with the saved
  cast and chapter pacing. The preview shares the book's sentence cache.
  Each preview releases its engine when it finishes. One scene can render
  per helper at a time.
  `409 conflict | preview-busy`, `400 preview-unavailable | preview-failed`.
  The response is transient and creates no bundle or job.

## 7. Voices, validate, misc

### GPU opt-in

The Windows installer ships a CPU helper. The shell passes its dedicated
`--gpu-overlay <dir>` path (`%LOCALAPPDATA%\Auloud\gpu-overlay`). On restart
it places `<dir>/site-packages` first on the helper's Python import path when
the overlay manifest is valid and removal is clear.

- `GET /api/gpu` -> `200 {detected, name, overlay, overlay_dir, active,
  restart_required, license_url}`.
  `detected` reports a readable `nvidia-smi -L` response. `name` is its first
  line or null. `overlay` is `none`, `installed`, or `broken` when the manifest
  is missing or mismatches the packaged pins. `overlay_dir` is a string or
  null. `active` reports whether this helper has imported the overlay's
  `onnxruntime`. `restart_required` reports an install or removal waiting
  for a new helper process.
- `POST /api/gpu/setup` (token required, body `{accept_license: true}`)
  -> `202` with the `gpu-setup` job. `400 license-not-accepted` for missing or
  false acceptance. `409 gpu-not-detected | gpu-setup-running | no-overlay-dir |
  gpu-requirements-missing | gpu-restart-required`.
  The job passes the packaged `gpu-requirements.txt` to pip with
  `--require-hashes --no-deps --only-binary :all: --target <dir>.partial`.
  It verifies the staged versions, writes `overlay-manifest.json`, and
  renames staging into place. The helper keeps using its original imports
  until restart.
- `DELETE /api/gpu` (token required) -> `200 {overlay: "none"}` or `409 busy`
  while jobs are queued or running. If this helper started with the overlay,
  it marks removal for restart so Windows can release the DLLs before the
  next helper clears the files. Otherwise it removes the directory immediately.
  `409 gpu-remove-failed` reports a failed removal.

- `GET /api/cast/voices?engine=` (default `kokoro`; must be a supported
  engine) -> `200 {voices, source: "engine"|"palette", engine,
  engine_version (package metadata, model never loaded), sample_text,
  text_hash (12-hex), details: [{name, locale, gender}], note}`.
- `GET /api/voices/{name}.wav` (never starts a job; `audio/wav`) ->
  `FileResponse` (immutable-cached versioned samples; `409
  {rule: "sample-missing", ...}` with the seeding command when absent).
- `POST /api/voices/sample` and `POST /api/voices/{name}/sample` (token
  required; `{voices?, regenerate? default false, engine?}`) -> `200
  {cached: true, ...}` when every clip is cached, else `202 {job_id, ...,
  coalesced}` (`coalesced: true` reuses an active superset job).
  `400 unknown-voice | bad-request`.
- `POST /api/books/{book_id}/validate` (token required; inline)
  -> `200 {book_id, valid, validation, bundles}` with `scribe validate`
  wording. Runs full checks and refreshes cached verdicts. Before a Wi-Fi
  send, the desktop calls this route and requires a passing result for the
  selected bundle's ID and path. `404 book-not-found`.
- `GET /api/health` -> `200 {ok: true}` (token rule follows app mode).
- `GET /api/version` -> `200` the ready-line versions object
  `{scribe, spec, api}` (token rule follows app mode; added Slice 16 for the
  client pin).
- `GET /api/drives` -> `200 {drives: [{path, removable}]}` (removable only;
  `[]` off Windows or on any failure, never an error).
- Book detail and validation add `revision` (opaque file snapshot digest),
  `size_bytes`, `source_start`, `source_end` (one-based), and `receipts` to
  each bundle. A missing snapshot gives null revision and size and cannot
  establish delivery. Each receipt has `bundle_path, bundle_id, revision,
  destination, time, status, current`. Status is `copied` for a verified
  folder copy or `received | updated | duplicate` for a tablet. Keep the
  latest success per export path, ID, destination and transport. A stale
  tablet revision means Previous version sent. Book `on_tablet` requires
  a current tablet receipt for every mapped export. The existing `transfer`
  stays the last folder record, including legacy records without revisions.
- `POST /api/books/{book_id}/receipts` (token required) accepts
  `{bundle, revision, destination, book_id, title, status}`. The URL names
  the source book. The body combines the selected relative path, revision
  and address with the tablet response. A mismatched tablet ID, changed
  revision or invalid export returns 409. Unknown outcomes return 400.
  Success returns the receipt. Never include the pairing code.
- `POST /api/books/{book_id}/transfer` (token required; `{destination
  (required absolute path), force? default false, bundle?}`; copies to
  `<destination>/<bundle-dirname>` with per-file size+hash verify) ->
  `202 {job_id, book_id, state, bundle, destination}`. `409
  no-valid-bundle | exists` (without force); `500 plan-failed`.
- `POST /api/books/{book_id}/open-folder` (token required; optional
  `{destination?}`, else the last transfer record; Windows only) ->
  `200 {opened, book_id}`. `400 open-unsupported` off Windows.

## 8. Version policy

- The contract version is the `api` integer (today `1`). Additive changes
  (new optional fields, new routes) keep the number; any breaking change
  (removed/renamed field or route, changed status code or auth rule) bumps it
  and is logged in `docs/DECISIONS.md`.
- `docs/api.md` changes in the same commit as the code it documents. The
  bundle format is a separate contract (`spec/bundle.md`) and never changes
  silently with this one.
