# V4 Tauri Shell: Scribe desktop app on Tauri 2 and Svelte 5

Status: TS15 complete. Installer work follows in [V4-Installer.md](V4-Installer.md). Decisions: D-222 (Tauri 2 + Svelte 5), D-223 (egui retired at parity), D-227 (dependencies). Contract: `docs/api.md` section 1 (CORS bullet).

**Goal:** replace the egui Scribe app (`scribe-rs/scribe-ui`) with a Tauri 2 app whose screens are Svelte 5 components, without moving any product logic out of the Python helper, and keep the egui app working until the new one reaches parity.

**Why (read this before any task):** the next screens are rich-text review screens. HTML renders rich text natively and egui does not. Agents can check a web UI with screenshots and Playwright. egui's `main.rs` needed splitting anyway. The owner measures resource use at the TS1 gate instead of assuming it.

**Architecture:**
- `scribe-rs/scribe-host/` (new library crate): the shell jobs moved out of `scribe-ui` unchanged, with their tests: `helper.rs` (spawn, ready line, token, watch), `machine.rs` (lifecycle states), `models.rs` (pinned Kokoro downloads), `send.rs` (Wi-Fi push to the tablet), `settings.rs` (settings file). `scribe-ui` depends on it, so egui keeps building.
- `scribe-rs/scribe-app/` (new): the standard Tauri layout. The frontend project (Svelte 5, TypeScript, Vite) is the folder root. The Rust crate is `scribe-rs/scribe-app/src-tauri/`, with the crate name `scribe-app`. It is a workspace member but NOT in `default-members`, so `cargo test` at the workspace root never needs Node.
- Data path: the frontend calls the helper's HTTP API directly (`fetch` with the `X-Auloud-Token` header). The helper allows only the Tauri origin through CORS (api.md section 1).
- Shell path: everything that is not the helper API is a Tauri command in `src-tauri/src/commands.rs` that calls `scribe-host`: helper connection and restart, settings, model manager, tablet send, licenses folder, open-file dialog (`tauri-plugin-dialog`).
- The token lives in Rust. `scribe-host` generates it and passes it to the helper through the environment. The frontend gets it from the `helper_connection` command and keeps it only in a module variable, never in `localStorage`, URLs, logs or error messages.
- View logic that is pure today (`scribe-ui/src/books.rs`, `cast.rs`, `progress.rs`, `render.rs`, `validate.rs`) moves to TypeScript under `src/lib/logic/`. The implementer translates its Rust unit tests one for one. The Rust tests are the specification.

**Tech stack:** Tauri 2 (2.13 line), Svelte 5 (runes), TypeScript, Vite, plain scoped CSS, Playwright (dev only), Node LTS. Unit tests for TypeScript use Node's built-in runner (`node --test`), because Vitest is not an approved dependency (D-227). Rust 2021 workspace (`scribe-rs/`), Python 3.11+ helper (`scribe/`).

## Global constraints (every task)

- No product logic in TypeScript or Rust: cast, attribution, spec and validation decisions come from the helper API. The frontend formats and arranges what the API returns.
- Use only the dependencies in D-227. For anything else, stop and ask the owner.
- Never put the token in a URL, `localStorage`, a log line, an error message or a screenshot fixture. Fixtures use the literal token `test-token`.
- `EventSource` and `<audio src>` cannot send the token header. Read SSE with `fetch` plus a stream reader, and play audio from a fetched `Blob` (`URL.createObjectURL`, revoked after playback).
- Svelte 5 runes syntax only (`$state`, `$derived`, `$effect`, `$props`). No Svelte 4 syntax (`export let`, `$:`, stores for local state).
- Every screen is usable with the keyboard alone and has text labels on every control. Playwright checks one keyboard path per screen.
- Plain scoped CSS in each component plus one `src/app.css` with the approved DESIGN.md tokens as CSS variables.
- No em-dashes and no arrow characters in code, comments or docs.
- The implementer makes one commit per task, with the subject `TSn: short summary` and no Co-Authored-By or "Generated with" lines. Stage only the files you changed.
- The platform is Windows 11 with PowerShell. Never claim something works on a clean machine or with Narrator unless the owner ran it; list it under "Owner checks".

## Test commands

- Rust (in `scribe-rs/`): `cargo test -p scribe-host`, `cargo test -p scribe-ui`, `cargo test -p scribe-app`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo deny check`.
- Python (in `scribe/`): `uv run --extra ui pytest <path> -q -rs`. The UI tests skip silently without the `ui` extra (D-212), so a task is done only when the summary shows **0 skipped** for its tests.
- Frontend (in `scribe-rs/scribe-app/`): `npm test` (node --test over `src/**/*.test.ts`), `npm run check` (svelte-check), `npx playwright test`, `npm run build`.
- Full app (in `scribe-rs/scribe-app/`): `npm run tauri build -- --debug`. It is slow, so run it only where a task says so.

## Playwright setup (used from TS1d on)

- Tests run against `npm run dev` (Vite) in Chromium. `src/lib/tauri.ts` exports `invoke`. When `window.__TAURI_INTERNALS__` is absent, `invoke` uses a mock (`src/lib/tauri-mock.ts`) that returns `{base_url: "http://127.0.0.1:8137", token: "test-token"}` for `helper_connection` and canned values for other commands.
- API responses are served with `page.route("http://127.0.0.1:8137/api/**", ...)` from the recorded fixtures in `scribe-rs/scribe-client/tests/data/`. Copy the needed files to `tests/fixtures/` and never edit the originals. New fixtures follow the same shape and are listed in `tests/fixtures/README.md` with the api.md section they come from.
- Each screen test saves a screenshot to `tests/screenshots/<screen>.png` (gitignored) and asserts on roles and text, not on pixels.

---

## TS0: Pin facts and versions (routine, Haiku; no code)

**Why:** later tasks must not guess version numbers, origin strings or flags. A wrong guess here becomes a silent CORS failure.

**Files:** Modify this plan's "Pinned facts" section (end of file); modify `docs/DECISIONS.md` D-227 only if a package name differs from the list there.

**Steps:**
1. With Context7 or the official docs, record with a URL each: the latest stable `tauri` crate and `@tauri-apps/cli` versions; the exact origin a Tauri 2 window uses on Windows and on Linux for bundled assets (expected `http://tauri.localhost` and `tauri://localhost`); how to set a CSP in `tauri.conf.json`; `tauri-plugin-dialog` version and its capability permission name; `svelte`, `@sveltejs/vite-plugin-svelte`, `svelte-check`, `vite`, `typescript`, `@playwright/test` versions and licenses; the Node LTS version and whether `node --test` runs `.ts` files with type stripping without flags on it.
2. If the origin strings differ from api.md section 1, stop and report, because the contract needs a fix first.

**Done when:** every item has a value and a URL in "Pinned facts".

## TS1a: Move the shell modules into `scribe-host` (routine, Haiku)

**Why:** the Tauri app and the egui app both need the helper lifecycle, model downloads, tablet send and settings. Moving the tested Rust code avoids rewriting 2,900 lines.

**Files:**
- Create: `scribe-rs/scribe-host/Cargo.toml`, `scribe-rs/scribe-host/src/lib.rs`
- Move (git mv, contents unchanged except `use crate::` paths): `scribe-rs/scribe-ui/src/{helper,machine,models,send,settings}.rs` to `scribe-rs/scribe-host/src/`
- Modify: `scribe-rs/Cargo.toml` (add `scribe-host` to `members` and `default-members`), `scribe-rs/scribe-ui/Cargo.toml` (depend on `scribe-host`; move `ureq`, `zip`, `sha2` to scribe-host if only those modules use them), `scribe-rs/scribe-ui/src/lib.rs` and `main.rs` (`use scribe_host::...`)

**Must not change:** any public function signature or behavior in the five modules; the settings file path and format (`%APPDATA%\Auloud\scribe-ui.settings`, so users keep their settings); `scribe-client`.

**Steps:**
1. Run `cargo test -p scribe-ui` and save the passing test names (the before list).
2. Move the files, fix imports, add `pub mod` lines in `scribe-host/src/lib.rs`.
3. Run `cargo test -p scribe-host -p scribe-ui`: every test from the before list must still exist and pass. Each test now runs in one of the two crates.

**Done when:** `cargo test -p scribe-host -p scribe-ui`, `cargo clippy --workspace --all-targets -- -D warnings` and `cargo deny check` pass, and the egui app still starts, meaning `cargo run -p scribe-ui` shows the window. If the agent cannot see the window, this is an owner check.

## TS1b: CORS for the Tauri origin in the helper (HIGH-RISK, Sonnet)

**Why:** without it every frontend call fails the browser preflight. It touches the helper's security middleware, so a mistake could expose the API to web pages.

**Files:**
- Modify: `scribe/ui/security.py` (`ALLOWED_ORIGINS`, an `is_allowed_origin` function), `scribe/ui/app.py` (the `_local_only` middleware and `create_app`), `scribe/cli.py` (`helper` command: `--dev-origin` option)
- Create: `scribe/tests/test_ui_cors.py`
- Modify: `docs/api.md` (move 9.1 into section 1, delete it from 9; done)

**Must not change:** the Host check order (the Host check always runs first), the token rule for non-preflight requests, the error shapes, existing tests in `tests/test_ui_server.py` and `tests/test_ui10_hardening.py`.

**Steps (test-first):**
1. Write `test_ui_cors.py` with one test per bullet of the api.md CORS contract: preflight from each allowed origin (204 and exact headers, no token needed), preflight from `http://evil.example` (403), preflight with a bad Host (421 before anything else), a real GET and an error response from an allowed origin (both carry `Access-Control-Allow-Origin` and `Vary: Origin`), a request with no Origin (no CORS headers, unchanged behavior), no `Access-Control-Allow-Credentials` anywhere, `--dev-origin` accepted for `http://localhost:5173` and rejected for `http://example.com` and `https://localhost:5173`.
2. Run them and confirm they fail.
3. Implement the rule in the existing middleware. Do not use a CORS library, because the rule is a few lines and must stay inside the Host/token middleware.
4. Run the new and existing UI tests.

**Done when:** `uv run --extra ui pytest tests/test_ui_cors.py tests/test_ui_server.py tests/test_ui10_hardening.py -q -rs` passes with 0 skipped, and `uv run pytest -q` is green.

## TS1c: Tauri app scaffold (routine, Haiku)

**Why:** the skeleton proves the shell, the helper spawn and the CSP before any screen work.

**Files:**
- Create: `scribe-rs/scribe-app/package.json` (scripts `dev`, `build`, `check`, `test`, `tauri`), `vite.config.ts`, `tsconfig.json`, `svelte.config.js`, `index.html`, `src/main.ts`, `src/App.svelte`, `src/app.css`, `.gitignore` (`node_modules/`, `dist/`, `tests/screenshots/`)
- Create: `scribe-rs/scribe-app/src-tauri/` (`Cargo.toml` depending on `scribe-host` and `scribe-client`, `build.rs`, `tauri.conf.json`, `capabilities/default.json`, `src/main.rs`, `src/commands.rs`)
- Modify: `scribe-rs/Cargo.toml` (add `scribe-app/src-tauri` to `members` only), `docs/08-Licenses.md` (rows from TS0, ticked when added)

**Must not change:** `scribe-host` public API; the helper API.

**Steps:**
1. `tauri.conf.json`: product name `Auloud Scribe`, identifier `app.auloud.scribe`, CSP `default-src 'self'; connect-src 'self' ipc: http://ipc.localhost http://127.0.0.1:*; img-src 'self' data: blob:; media-src 'self' blob:; style-src 'self'` (adjust only as TS0's docs require), one window 1100x760, minimum 900x600.
2. `capabilities/default.json`: the main window only, `core:default` plus the dialog open permission. No `remote` section.
3. `commands.rs`: `helper_connection() -> {state, base_url, token}` and `restart_helper()`, wrapping `scribe_host::helper` the way `scribe-ui/src/main.rs` does (read its `pump()`). Emit a `helper-state` event on every lifecycle change. Kill the helper on app exit.
4. Unit-test the command result shaping in `src-tauri/src/commands.rs` (`#[cfg(test)]`) without spawning a helper.

**Done when:** `cargo test -p scribe-app`, `npm run build`, `npm run check` pass, and `npm run tauri dev` opens a window that shows the helper state text (owner check).

## TS1d: Frontend foundation (routine, Haiku)

**Why:** every screen needs the same API client, error handling, SSE reader and mock. Writing them once keeps screens small.

**Files:**
- Create: `src/lib/tauri.ts`, `src/lib/tauri-mock.ts`, `src/lib/api/client.ts` (fetch wrapper: base URL plus token header, JSON body, parses the `{file, rule, message}` error envelope into an `ApiError`), `src/lib/api/types.ts` (types for every response in api.md sections 3 to 7, field names exactly as in the fixtures), `src/lib/api/sse.ts` (fetch stream reader: `id:`/`data:` lines, `: ping` comments ignored, resume with `Last-Event-ID`), `src/lib/api/*.test.ts`
- Create: `playwright.config.ts`, `tests/fixtures/`, `tests/helpers.ts` (route installer)

**Must not change:** api.md. The types follow it. If a fixture disagrees with api.md, stop and report.

**Steps (test-first):** tests for the error-envelope parsing (use `error-400-job.json`, `error-403.json`, `error-404-book.json`), the token header on every method, and the SSE parser over `events-sample.txt` (same event count and ids as `scribe-client`'s SSE test).

**Done when:** `npm test` and `npm run check` pass.

## TS1e: Books screen (routine, Haiku)

**Why:** the first real screen, and the one the TS1 gate measures.

**Files:** Create `src/lib/logic/books.ts` (port of `scribe-ui/src/books.rs` minus `stepper`, which TS4 ports), `src/lib/logic/books.test.ts` (each Rust test translated), `src/screens/Books.svelte`, `tests/books.spec.ts`. Add an "Add book" button that opens the dialog plugin (EPUB and PDF filters) and uploads the file with `POST /api/books/upload` (multipart field `file`). Read `books_ui` in `scribe-ui/src/main.rs` for the behavior to match.

**Done when:** `npm test`, `npm run check`, `npx playwright test tests/books.spec.ts` pass; the screenshot shows a filled list from a new `tests/fixtures/books-list.json` (shape from api.md section 3, three books in different states) and the empty state from `books-empty.json`.

## TS1 gate (owner, before TS2)

The owner starts the release build made by `npm run tauri build` and records in `docs/test-log.md`:
1. Idle RAM after 60 s on the Books screen: the sum of `scribe-app.exe` and all `msedgewebview2.exe` children (Task Manager, details view), not counting the Python helper. Reference: egui 282 MB (D-159).
2. Cold start: the time from double-click until the Books list is visible.
3. Windows Narrator reads the book rows, the status chips and the Add book button.

If RAM is clearly worse than egui, cold start feels slow, or Narrator fails, stop and report. Decide with the owner before TS2 (D-222 revisit clause).

---

## Parity tasks (after the gate)

Each parity task follows the same pattern: read the named egui function in `scribe-ui/src/main.rs` for behavior; port the named pure Rust module to `src/lib/logic/` with its tests translated; build the screen in `src/screens/`; add a Playwright spec with a screenshot and one keyboard-only path. A parity task is done when `npm test`, `npm run check` and the task's Playwright spec pass.

| Task | Class | Screen and egui source | Logic to port | Why it matters |
|---|---|---|---|---|
| TS2 | routine | Helper halt screens and retry (`halt_ui`, `machine.rs` states) | none (states come from `helper-state` events) | Users must see why the helper did not start and how to fix it |
| TS3 | routine | Jobs screen and always-visible jobs tray (`jobs_ui`, `tray_ui`, `job_row`) plus the quit guard (`quit_intercept`; Tauri `CloseRequested` event) | `progress.rs` | Long renders: pause, resume, cancel and a warning before quitting with live jobs |
| TS4 | routine | Book detail stepper (`stepper_ui`), plus the Books row select, Cancel draft and Remove with its confirm (left out of TS1e; Cancel needs `progress.rs` `can_cancel` from TS3) | `books.rs` `stepper` | Shows where each book is in draft, cast, render, validate, send |
| TS5 | routine | Cast table (`cast_ui`): voice per character, speed, first person, audition | `cast.rs` (not `decode_wav`: play the fetched WAV blob in an `<audio>` element) | Daily editing screen; must handle 150 rows smoothly (plain table, CSS `content-visibility`; no virtualization dependency) |
| TS6 | routine | Overrides (`quotes_ui`) with paging | `cast.rs` `page_window`, `speaker_options` | Fixes for single quotes; foundation for the review screen (TS16) |
| TS7 | routine | Cast report (`report_ui`) | none | Shows rule and confidence counts from the API |
| TS8 | routine | Render form, plan and build (`render_ui`) | `render.rs` | Chapter or page selection rules (one form wins) must match egui exactly |
| TS9 | routine | Validate (`validate_ui`) | `validate.rs` | Pass or fail per bundle before sending |
| TS10 | HIGH-RISK (Sonnet) | Send to tablet (`send_ui`): Wi-Fi push via a `send_bundle` command wrapping `scribe_host::send` with progress events; USB/drive transfer via `POST /api/books/{id}/transfer` | none | Carries the tablet pairing code; must never log it or keep it after the send |
| TS11 | HIGH-RISK (Sonnet) | Models manager (`models_ui`) via commands wrapping `scribe_host::models` (status, download with byte progress events, verify, cancel) | none | Downloads hundreds of MB with sha256 pinning; a wrong path or a skipped hash check is a security bug |
| TS12 | routine | Voices browser with samples (`voices_ui`) and Settings (`settings_ui`: workspace, device, helper path, keep awake) | none | Settings writes go through `scribe_host::settings` (shell) or `PUT /api/settings` (helper), exactly as egui splits them |
| TS13 | routine | First-run wizard (`wizard_ui`) and Licenses (`licenses_ui`, a `licenses` command wrapping the moved `licenses.rs` logic in `scribe-host`) | `licenses.rs` moves to `scribe-host` (filesystem) | First impression for new users; licenses screen is a license obligation |

## TS14: Parity check and egui retirement (owner gate, then routine)

**Why:** D-223 retires egui only when nothing is lost.

**Steps:** an Opus reviewer compares every egui screen function in `scribe-ui/src/main.rs` with the Tauri screens and lists the gaps. Each gap becomes a task. When the list is empty and the owner signs off: set D-223 to "In effect", add the ABANDONED banner to `docs/rust-port.md`, write `docs/ui-runbook.md` for the Tauri app (the old one moves to `docs/archive/v3/`), and update AGENTS.md commands.

**Parity review (2026-12-06):** Compared the egui screen functions and their state transitions with the corresponding Tauri screens. Closed the gaps below and applied the owner's instruction to retire egui once the parity list was empty.

| egui reference | Tauri coverage and findings |
|---|---|
| `halt_ui`, `retry`, `settings_ui` | Halt and Retry, device and path settings, plus keep-awake through the helper. Settings and Licenses remain reachable when the helper is down. |
| `books_ui`, `add_book`, `stepper_ui` | Native ebook upload, draft cancellation, confirmed removal, and all six stepper rows. Fixed the selected book and render form resetting on a tab switch. |
| `jobs_ui`, `tray_ui`, `job_row`, `quit_intercept` | Live and historical jobs, counts, timing, scan progress, controls, and the quit prompt. Running is labeled in the row. |
| `render_ui`, `validate_ui` | Chapter and PDF page selection, device, speed, plan, queueing, and findings. Fixed the previous validation staying visible after a new build was queued. A device or speed change also invalidates the plan. |
| `cast_ui`, `quotes_ui`, `report_ui` | Cast editing, conflict recovery, quote and regex overrides, and report. Fixed the default low-confidence filter and cleared the loaded report after a cast write. The egui Cast and Validate top-level tabs were placeholders for sections under Books. |
| `send_ui` | Wi-Fi sends with progress and USB copies that the helper verifies. Fixed the tablet address resetting across books. The pairing code remains scoped to the send form under TS10. |
| `voices_ui`, `ensure_audio` | Kokoro and Piper catalogs, sample generation, playback and Stop. Kept playback available when changing tabs and limited the app to one playing sample. |
| `models_ui`, `wizard_ui`, `licenses_ui` | Verified downloads, sideload, deletion, first-run setup and the shared license reader. |

Automated results are in [the test log](../test-log.md). The [runbook](../ui-runbook.md) lists the remaining hands-on Windows checks and installer acceptance work.

## TS15: Apply DESIGN.md

**Why:** the visual direction comes from one approved design for both apps, not screen by screen. Replace the token values in `src/app.css`, add light and dark themes following the Windows setting (`prefers-color-scheme`), and refresh every Playwright screenshot. Split into one task per screen group when DESIGN.md exists.

**Complete (2026-12-06):** The shell uses the On Air palette, the local Source Serif 4 and Roboto Condensed fonts, and the workflow rail. The book workflow, Cast, Jobs, Voices, Models, Setup, Settings, Licenses, and halt screens use the shared styles. All 71 Playwright tests passed in each theme, and 22 screen captures were regenerated per theme. Browser checks cover system theme switching, local fonts, reduced motion, and keyboard navigation at 130% text size. Narrator and Windows display scaling remain owner checks.

## TS16: Attribution review in Overrides

Use the existing Overrides list and Review scene for context. Label speakers with text and color. Search the whole book and filter by resolved speaker or low confidence. Reassign a quote through the existing cast edit. Keep local suggestions experimental. Send one quote to the local model only on request and require an explicit edit before changing the cast. See [the helper contract](../api.md) and [the pilot results](../perf/local-speaker-suggestions-2026-12-09.md).

## Owner checks (cannot be verified by agents)

- TS1 gate (RAM, cold start, Narrator).
- Narrator pass per screen group after TS15.
- 125% and 150% display scaling.
- A real Wi-Fi send to the tablet (TS10).

## Pinned facts (TS0 fills this)

Checked 2026-12-05 against the crates.io and npm registries, Node release index, and Context7 (Tauri, Node.js docs). Re-check before a task pins these again.

| Fact | Value | Source URL |
|---|---|---|
| tauri crate / @tauri-apps/cli | `tauri` 2.13.0 is the crates.io max stable (2.13 line confirmed, no flag needed). `@tauri-apps/cli` 2.13.0. | https://crates.io/crates/tauri ; https://www.npmjs.com/package/@tauri-apps/cli |
| tauri-build crate (not on the 2.13 line) | 2.8.0 is the max stable. tauri 2.13.0 depends on `tauri-build = "^2.8.0"`, so the scaffold uses `tauri-build = "2.8"`. This differs from D-227 wording. | https://crates.io/crates/tauri-build ; https://crates.io/api/v1/crates/tauri/2.13.0/dependencies |
| Tauri origin on Windows | `http://tauri.localhost` (bundled assets). Default; `app > windows > useHttpsScheme` is `false` unless set. Matches the api.md CORS contract. | https://tauri.app/reference/config/ |
| Tauri origin on Linux | `tauri://localhost` (the same scheme on macOS). Matches the api.md CORS contract. | https://tauri.app/reference/config/ |
| CSP config key | `app.security.csp` in `tauri.conf.json` (a directive string, e.g. `"default-src 'self'; connect-src ipc: http://ipc.localhost"`; the CSP page also shows an object form of directives). Tauri adds nonces and hashes to bundled assets at build time. | https://tauri.app/security/csp/ ; https://tauri.app/reference/config/ |
| tauri-plugin-dialog and permission | Crate `tauri-plugin-dialog` 2.9.0. npm package is `@tauri-apps/plugin-dialog` 2.9.0 (`tauri-plugin-dialog` on npm returns 404). Permission to add in `capabilities/default.json`: `dialog:allow-open` (`dialog:default` also includes it). | https://tauri.app/plugin/dialog/ ; https://crates.io/crates/tauri-plugin-dialog ; https://www.npmjs.com/package/@tauri-apps/plugin-dialog |
| svelte / @sveltejs/vite-plugin-svelte / svelte-check | `svelte` 5.60.2; `@sveltejs/vite-plugin-svelte` 7.3.3 (peers `vite ^8`, `svelte ^5.46.4`; engines `^20.19 \|\| ^22.12 \|\| >=24`); `svelte-check` 4.7.9 (peers `svelte ^4 \|\| ^5`, `typescript ^5 \|\| ^6`). | https://www.npmjs.com/package/svelte ; https://www.npmjs.com/package/@sveltejs/vite-plugin-svelte ; https://www.npmjs.com/package/svelte-check |
| vite / typescript / @playwright/test | `vite` 8.4.1 (engines `^20.19.0 \|\| >=22.12.0`). `typescript`: npm latest is 7.0.2, but svelte-check 4.7.9 only declares `^5 \|\| ^6`, so pin **6.0.3** (latest 6.x) until svelte-check accepts 7. `@playwright/test` 1.65.2 (engines `node >=20`). | https://www.npmjs.com/package/vite ; https://www.npmjs.com/package/typescript ; https://www.npmjs.com/package/svelte-check ; https://www.npmjs.com/package/@playwright/test |
| Node LTS, and `node --test` on `.ts` | LTS line is 26 (codename Lithium); latest LTS 26.14.0 (2026-11-30); local v26.13.0 is the same line. Type stripping is stable and on by default (stable since v25.2.0 and v24.12.0; default since v23.6.0), so no flags. Verified locally on v26.13.0: `node --test "src/**/*.test.ts"` ran a `.ts` test that imported `./sample.ts` and passed (1 pass). Limits: erasable syntax only (no `enum`, `namespace`, parameter properties), relative imports must end in `.ts`, tsconfig `paths` is ignored, and Node 26 removed `--experimental-transform-types`. Logic files that tests import must not import Svelte or Vite aliases. | https://nodejs.org/dist/index.json ; https://nodejs.org/en/about/previous-releases ; https://nodejs.org/api/typescript.html ; https://nodejs.org/api/test.html |

**Licenses (from each registry entry; the task adds the matching rows to `docs/08-Licenses.md`):**

| Package | Version | License | Source URL |
|---|---|---|---|
| @tauri-apps/cli | 2.13.0 | Apache-2.0 OR MIT | https://www.npmjs.com/package/@tauri-apps/cli |
| @tauri-apps/api | 2.13.0 | Apache-2.0 OR MIT | https://www.npmjs.com/package/@tauri-apps/api |
| @tauri-apps/plugin-dialog | 2.9.0 | MIT OR Apache-2.0 | https://www.npmjs.com/package/@tauri-apps/plugin-dialog |
| svelte | 5.60.2 | MIT | https://www.npmjs.com/package/svelte |
| @sveltejs/vite-plugin-svelte | 7.3.3 | MIT | https://www.npmjs.com/package/@sveltejs/vite-plugin-svelte |
| svelte-check | 4.7.9 | MIT | https://www.npmjs.com/package/svelte-check |
| vite | 8.4.1 | MIT | https://www.npmjs.com/package/vite |
| typescript | 6.0.3 | Apache-2.0 | https://www.npmjs.com/package/typescript |
| @playwright/test | 1.65.2 | Apache-2.0 | https://www.npmjs.com/package/@playwright/test |

Crate licenses (for the same row in `docs/08-Licenses.md`): `tauri` 2.13.0, `tauri-build` 2.8.0 and `tauri-plugin-dialog` 2.9.0 are each Apache-2.0 OR MIT (crates.io).
