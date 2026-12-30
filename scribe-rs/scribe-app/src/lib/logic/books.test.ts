import assert from "node:assert/strict";
import { test } from "node:test";
import { readFileSync } from "node:fs";
import type { BookDetail, BookSummary, Job } from "../api/types.ts";
import { bookStatus, cancellableDraft, bookStatusTone, draftProgress, jobBookTitle, shortTitle, stepper } from "./books.ts";

const job = (over: Partial<Job>): Job => ({ id: "", book_id: "", kind: "build", state: "queued", summary: { cached: 0, rendered: 0, audio_ms: 0, wall_s: 0 }, ...over }) as Job;
const book = (over: Partial<BookSummary>): BookSummary => ({ id: "", title: "", draft_status: "none", rendering: false, rendering_percent: null, ...over }) as BookSummary;

test("draft_progress_names_state_and_count", () => {
  const running = job({ book_id: "b1", kind: "draft", state: "running", summary: { rendered: 40, cached: 10, audio_ms: 0, wall_s: 0 } });
  assert.equal(draftProgress([running], "b1"), "running: 50 sentences");
  assert.equal(draftProgress([running], "b2"), null);
  assert.equal(draftProgress([{ ...running, state: "done" }], "b1"), null);
  assert.equal(draftProgress([], "b1"), null);
});

test("cancel_draft_only_for_cancellable_draft_jobs", () => {
  const draft = (state: Job["state"], id = "j1") => job({ id, book_id: "b1", kind: "draft", state });
  assert.equal(cancellableDraft([draft("running")], "b1")?.id, "j1");
  assert.equal(cancellableDraft([draft("queued")], "b1")?.id, "j1");
  assert.equal(cancellableDraft([draft("interrupted")], "b1"), null);
  assert.equal(cancellableDraft([draft("done")], "b1"), null);
  assert.equal(cancellableDraft([job({ book_id: "b1", kind: "build", state: "running" })], "b1"), null);
  assert.equal(cancellableDraft([draft("running")], "b2"), null);
});

test("null_metadata_fields_parse", () => {
  // Fresh PDF upload with no readable metadata: null fields must not break the row helpers.
  const row = JSON.parse(`{"id": "book-1", "title": "Kent Andrew Parejas-1", "author": null, "source_file": null,
    "source_type": null, "chapters": 0, "sentences": 0, "drafted": false, "cast_edited": false, "rendering": false,
    "rendering_percent": null, "draft_status": "drafting", "bundles": 0, "valid": false, "on_tablet": false}`) as BookSummary;
  assert.equal(row.author, null);
  assert.equal(row.source_file, null);
  assert.equal(row.source_type, null);
  assert.equal(shortTitle(row.title), "Kent Andrew Parejas-1");
  assert.equal(bookStatus(row), "Drafting");
});

test("long_titles_truncate_on_char_boundaries", () => {
  assert.equal(shortTitle("Short"), "Short");
  const short = shortTitle("A".repeat(200));
  assert.equal([...short].length, 60);
  assert.ok(short.endsWith("…"));
  // Astral characters are one code point each, never split.
  assert.equal([...shortTitle("😀".repeat(200))].length, 60);
  assert.equal([...shortTitle("é".repeat(200))].length, 60);
});

test("job_titles_prefer_short_book_titles", () => {
  const books = [book({ id: "b1", title: "A Title" })];
  assert.equal(jobBookTitle(books, job({ book_id: "b1", kind: "build" })), "A Title");
  assert.equal(jobBookTitle(books, job({ book_id: "gone", kind: "build" })), "gone");
  assert.equal(jobBookTitle([], job({ kind: "voices-sample" })), "voices-sample");
});

test("status_chip_prefers_rendering", () => {
  const b = book({ draft_status: "done", rendering: true, rendering_percent: 42 });
  assert.equal(bookStatus(b), "Making audio 42%");
  b.rendering_percent = null;
  assert.equal(bookStatus(b), "Making audio");
  b.rendering = false;
  assert.equal(bookStatus(b), "Draft ready");
});

test("only_a_failed_or_cancelled_draft_warns", () => {
  const b = book({ draft_status: "failed" });
  assert.equal(bookStatusTone(b), "warn");
  b.draft_status = "cancelled";
  assert.equal(bookStatusTone(b), "warn");
  // A render in flight reads neutral even when a past draft failed.
  b.rendering = true;
  assert.equal(bookStatusTone(b), "neutral");
  for (const state of ["done", "drafting", "queued", ""]) {
    b.rendering = false;
    b.draft_status = state as BookSummary["draft_status"];
    assert.equal(bookStatusTone(b), "neutral", state);
  }
});

const detail = (over: Partial<BookDetail>): BookDetail =>
  ({ id: "b", draft_status: "none", chapters: [], total_sentences: 0, cast: {}, bundles: [], valid: false, validation: [], on_tablet: false, ...over }) as BookDetail;
const stateOf = (steps: ReturnType<typeof stepper>, label: string) => steps.find((s) => s.label === label)?.status;
const bundle = (valid: boolean) => ({ id: "b1", path: "bundles/b1", chapters: 1, duration_ms: 60000, valid, errors: [] });

test("the transfer step distinguishes partial, stale and folder receipts", () => {
  for (const [status, current, note] of [
    ["received", true, "some audiobooks received"],
    ["updated", false, "previous version sent"],
    ["copied", true, "copied to folder"],
  ] as const) {
    const receipts = [{ status, current, destination: "target" }];
    const steps = stepper(detail({ bundles: [{ ...bundle(true), receipts }, bundle(true)] }), false);
    assert.equal(steps.find((s) => s.label === "transfer")?.note, note);
    assert.equal(stateOf(steps, "transfer"), "pending");
  }
});

test("an unchecked bundle keeps the check pending even with another verified bundle", () => {
  const mixed = { valid: true, validation_status: "needs_revalidation" } as const;
  assert.equal(bookStatus(book({ ...mixed, bundles: 2 })), "Audio needs checking");
  const steps = stepper(detail({ ...mixed, bundles: [bundle(true), bundle(false)] }), false);
  assert.equal(stateOf(steps, "validate"), "pending");
});

test("recorded_drafted_book_steps_truthfully", () => {
  const recorded = JSON.parse(readFileSync(new URL("../../../tests/fixtures/book-detail.json", import.meta.url), "utf8")) as BookDetail;
  assert.equal(recorded.drafted, true);
  const steps = stepper(recorded, false);
  assert.deepEqual(
    ["extract", "draft", "cast", "render", "validate", "transfer"].map((l) => stateOf(steps, l)),
    ["done", "done", "done", "pending", "pending", "pending"],
  );
});

test("fresh_book_is_all_pending", () => {
  assert.ok(stepper(detail({}), false).every((s) => s.status === "pending"));
});

test("full_book_with_stale_cast_steps_truthfully", () => {
  const full = detail({
    draft_status: "done",
    chapters: [{ index: 1, title: "Ch 1", sentences: 10, est_seconds: 60 }],
    total_sentences: 10,
    cast: { has_narrator: true } as BookDetail["cast"],
    bundles: [bundle(true)] as BookDetail["bundles"],
    valid: true,
    on_tablet: true,
  });
  const steps = stepper(full, true);
  assert.ok(steps.every((s) => s.status === "done"));
  assert.match(steps.find((s) => s.label === "cast")!.note, /cast changed/);
});

test("failed_draft_and_invalid_bundle_flag", () => {
  const steps = stepper(detail({ draft_status: "failed", bundles: [bundle(false)] as BookDetail["bundles"] }), false);
  assert.equal(stateOf(steps, "draft"), "failed");
  assert.equal(stateOf(steps, "validate"), "failed");
  assert.equal(stateOf(steps, "render"), "done");
});
