import assert from "node:assert/strict";
import { test } from "node:test";
import type { BookDetail, BundleEntry, Job, ValidateResult } from "../api/types.ts";
import {
  evaluateTrackedJob,
  findMatchingBundle,
  formatTabletEndpoint,
  formatTabletLabel,
  sanitizeDiscoveredTablets,
  verifyHandoffExport,
} from "./send.ts";

function makeJob(overrides: Partial<Job> = {}): Job {
  return {
    id: "job-1",
    book_id: "book-alice",
    kind: "build",
    state: "running",
    created: "2026-10-11T13:45:25Z",
    updated: "2026-10-11T13:45:25Z",
    pid: null,
    exit: null,
    summary: { cached: 0, rendered: 0, audio_ms: 0, wall_s: 0 },
    error: null,
    chapters: "1",
    pages: null,
    device: "auto",
    source_file: "book.epub",
    voices: null,
    engine: null,
    engine_version: null,
    text_hash: null,
    bundle: null,
    destination: null,
    dest_bundle: null,
    bundle_id: "bundle-1",
    bundle_revision: "rev-1",
    bytes_total: null,
    bytes_copied: null,
    verification: null,
    ...overrides,
  };
}

function makeBundle(overrides: Partial<BundleEntry> = {}): BundleEntry {
  return {
    id: "bundle-1",
    path: "bundles/book-alice-ch1",
    revision: "rev-1",
    chapters: 1,
    duration_ms: 60000,
    validation_status: "verified",
    valid: true,
    errors: [],
    ...overrides,
  };
}

function makeDetail(overrides: Partial<BookDetail> = {}): BookDetail {
  return {
    id: "book-alice",
    title: "Alice",
    author: "Lewis Carroll",
    source_file: "alice.epub",
    source_sha256: "abc",
    drafted: true,
    draft_status: "done",
    draft_error: null,
    cast_edited: false,
    rendering: false,
    rendering_percent: null,
    chapters: [{ index: 1, title: "One", sentences: 10, est_seconds: 30 }],
    total_sentences: 10,
    cast: { characters: 0, aliases: 0, overrides: 0, character_names: [], has_narrator: true },
    bundles: [makeBundle()],
    bundles_dir: "bundles",
    validation_status: "verified",
    valid: true,
    validation: [],
    on_tablet: false,
    transfer: null,
    speech_review: [],
    ...overrides,
  };
}

function makeValidate(overrides: Partial<ValidateResult> = {}): ValidateResult {
  return {
    book_id: "book-alice",
    valid: true,
    validation: [],
    bundles: [makeBundle()],
    ...overrides,
  };
}

test("formatTabletEndpoint and formatTabletLabel format IPv4, IPv6, and optional device names", () => {
  assert.equal(formatTabletEndpoint({ address: " 192.168.1.42 ", port: 8765 }), "192.168.1.42:8765");
  assert.equal(formatTabletEndpoint({ address: "fe80::1", port: 8765 }), "[fe80::1]:8765");
  assert.equal(formatTabletEndpoint({ address: "[::1]", port: 8765 }), "[::1]:8765");
  assert.equal(
    formatTabletLabel({ address: "192.168.1.42", port: 8765, device_name: "Galaxy Tab A7" }),
    "Galaxy Tab A7 (192.168.1.42:8765)",
  );
  assert.equal(
    formatTabletLabel({ address: "192.168.1.42", port: 8765, device_name: "   " }),
    "192.168.1.42:8765",
  );
});

test("sanitizeDiscoveredTablets filters invalid entries and deduplicates by endpoint", () => {
  assert.deepEqual(sanitizeDiscoveredTablets(null), []);
  assert.deepEqual(
    sanitizeDiscoveredTablets([
      { address: "192.168.1.42", port: 8765, device_name: "Tab A7" },
      { address: " 192.168.1.42 ", port: 8765, device_name: "Duplicate" },
      { address: "", port: 8765, device_name: "Blank IP" },
      { address: "192.168.1.43", port: 0, device_name: "Bad port 0" },
      { address: "192.168.1.44", port: 70000, device_name: "Bad port high" },
      { address: "192.168.1.45", port: 8766, device_name: "" },
    ]),
    [
      { address: "192.168.1.42", port: 8765, device_name: "Tab A7" },
      { address: "192.168.1.45", port: 8766, device_name: "" },
    ],
  );
});

test("evaluateTrackedJob ignores unrelated jobs and waits for the exact queued job id", () => {
  const otherDone = makeJob({ id: "job-old", state: "done", exit: 0 });
  assert.deepEqual(
    evaluateTrackedJob({ bookId: "book-alice", jobId: "job-new" }, [otherDone], "book-alice"),
    { kind: "wait" },
  );
  const running = makeJob({ id: "job-new", state: "running" });
  assert.deepEqual(
    evaluateTrackedJob({ bookId: "book-alice", jobId: "job-new" }, [running, otherDone], "book-alice"),
    { kind: "wait" },
  );
});

test("evaluateTrackedJob returns verify only on clean done with exact bundle_id and bundle_revision", () => {
  const done = makeJob({ id: "job-1", state: "done", exit: 0, bundle_id: "b-1", bundle_revision: "rev-1" });
  const decision = evaluateTrackedJob({ bookId: "book-alice", jobId: "job-1" }, [done], "book-alice");
  assert.equal(decision.kind, "verify");
  if (decision.kind === "verify") {
    assert.equal(decision.bundleId, "b-1");
    assert.equal(decision.bundleRevision, "rev-1");
  }
});

test("evaluateTrackedJob blocks review pause (paused exit 3), other stops, errors, missing metadata, and changed book", () => {
  const reviewPause = evaluateTrackedJob(
    { bookId: "book-alice", jobId: "job-1" },
    [makeJob({ id: "job-1", state: "paused", exit: 3 })],
    "book-alice",
  );
  assert.equal(reviewPause.kind, "block");
  if (reviewPause.kind === "block") assert.match(reviewPause.reason, /speech review/i);

  const manualPause = evaluateTrackedJob(
    { bookId: "book-alice", jobId: "job-1" },
    [makeJob({ id: "job-1", state: "paused", exit: 0 })],
    "book-alice",
  );
  assert.equal(manualPause.kind, "block");
  if (manualPause.kind === "block") assert.match(manualPause.reason, /paused/i);

  const failed = evaluateTrackedJob(
    { bookId: "book-alice", jobId: "job-1" },
    [makeJob({ id: "job-1", state: "failed", error: { file: "build", rule: "synth", message: "boom" } })],
    "book-alice",
  );
  assert.equal(failed.kind, "block");
  if (failed.kind === "block") assert.match(failed.reason, /boom/);

  const cancelled = evaluateTrackedJob(
    { bookId: "book-alice", jobId: "job-1" },
    [makeJob({ id: "job-1", state: "cancelled" })],
    "book-alice",
  );
  assert.equal(cancelled.kind, "block");

  const missingMeta = evaluateTrackedJob(
    { bookId: "book-alice", jobId: "job-1" },
    [makeJob({ id: "job-1", state: "done", exit: 0, bundle_id: "b-1", bundle_revision: null })],
    "book-alice",
  );
  assert.equal(missingMeta.kind, "block");
  if (missingMeta.kind === "block") assert.match(missingMeta.reason, /export ID and revision/i);

  const changedBook = evaluateTrackedJob(
    { bookId: "book-alice", jobId: "job-1" },
    [makeJob({ id: "job-1", state: "done", exit: 0 })],
    "book-moby",
  );
  assert.equal(changedBook.kind, "block");
  if (changedBook.kind === "block") assert.match(changedBook.reason, /active book changed/i);
});

test("verifyHandoffExport approves exact valid id/revision with empty speech_review", () => {
  const other = makeBundle({ id: "bundle-old", path: "bundles/book-alice-full", revision: "rev-0" });
  const target = makeBundle({ id: "bundle-2", path: "bundles/book-alice-ch1", revision: "rev-2" });
  const params = {
    trackedBookId: "book-alice",
    selectedBookId: "book-alice",
    bundleId: "bundle-2",
    bundleRevision: "rev-2",
    validated: makeValidate({ bundles: [other, target] }),
    freshDetail: makeDetail({ bundles: [other, target], speech_review: [] }),
  };
  const result = verifyHandoffExport(params);
  assert.equal(verifyHandoffExport({ ...params, freshDetail: { ...params.freshDetail, speech_review: undefined } }).ok, false);
  assert.equal(verifyHandoffExport({ ...params, validated: { ...params.validated, valid: false } }).ok, false);
  assert.equal(result.ok, true);
  if (result.ok) {
    assert.equal(result.bundle.path, "bundles/book-alice-ch1");
    assert.equal(result.bundle.id, "bundle-2");
    assert.equal(result.bundle.revision, "rev-2");
  }
});

test("verifyHandoffExport blocks changed book, pending speech_review, missing, stale, and invalid exports", () => {
  const changed = verifyHandoffExport({
    trackedBookId: "book-alice",
    selectedBookId: "book-moby",
    bundleId: "bundle-1",
    bundleRevision: "rev-1",
    validated: makeValidate(),
    freshDetail: makeDetail(),
  });
  assert.equal(changed.ok, false);
  if (!changed.ok) assert.match(changed.reason, /active book changed/i);

  const review = verifyHandoffExport({
    trackedBookId: "book-alice",
    selectedBookId: "book-alice",
    bundleId: "bundle-1",
    bundleRevision: "rev-1",
    validated: makeValidate(),
    freshDetail: makeDetail({
      speech_review: [{ id: "f1", chapter: 1, sid: 2, text: "Hi", reasons: ["gap"], failure: false, retried: false }],
    }),
  });
  assert.equal(review.ok, false);
  if (!review.ok) assert.match(review.reason, /speech review/i);

  const missing = verifyHandoffExport({
    trackedBookId: "book-alice",
    selectedBookId: "book-alice",
    bundleId: "bundle-missing",
    bundleRevision: "rev-1",
    validated: makeValidate(),
    freshDetail: makeDetail(),
  });
  assert.equal(missing.ok, false);
  if (!missing.ok) assert.match(missing.reason, /missing/i);

  const stale = verifyHandoffExport({
    trackedBookId: "book-alice",
    selectedBookId: "book-alice",
    bundleId: "bundle-1",
    bundleRevision: "rev-1",
    validated: makeValidate({ bundles: [makeBundle({ revision: "rev-2" })] }),
    freshDetail: makeDetail({ bundles: [makeBundle({ revision: "rev-2" })] }),
  });
  assert.equal(stale.ok, false);
  if (!stale.ok) assert.match(stale.reason, /stale/i);

  const invalid = verifyHandoffExport({
    trackedBookId: "book-alice",
    selectedBookId: "book-alice",
    bundleId: "bundle-1",
    bundleRevision: "rev-1",
    validated: makeValidate({ bundles: [makeBundle({ valid: false, validation_status: "invalid" })] }),
    freshDetail: makeDetail({ bundles: [makeBundle({ valid: false, validation_status: "invalid" })] }),
  });
  assert.equal(invalid.ok, false);
  if (!invalid.ok) assert.match(invalid.reason, /validation/i);

  const staleDetail = verifyHandoffExport({
    trackedBookId: "book-alice",
    selectedBookId: "book-alice",
    bundleId: "bundle-1",
    bundleRevision: "rev-1",
    validated: makeValidate(),
    freshDetail: makeDetail({ bundles: [makeBundle({ revision: "rev-other" })] }),
  });
  assert.equal(staleDetail.ok, false);
  if (!staleDetail.ok) assert.match(staleDetail.reason, /stale/i);
});

test("findMatchingBundle matches exact verified id, revision, and preferred path", () => {
  const b1 = makeBundle({ id: "b1", path: "bundles/b1-a", revision: "r1", valid: true });
  const b2 = makeBundle({ id: "b1", path: "bundles/b1-b", revision: "r1", valid: true });
  const b3 = makeBundle({ id: "b1", path: "bundles/b1-bad", revision: "r1", valid: false });
  assert.equal(findMatchingBundle([b3, b1, b2], { bundleId: "b1", bundleRevision: "r1", bundlePath: "bundles/b1-b" })?.path, "bundles/b1-b");
  assert.equal(findMatchingBundle([b3], { bundleId: "b1", bundleRevision: "r1" }), null);
  assert.equal(findMatchingBundle([b1], { bundleId: "b1", bundleRevision: "r1", bundlePath: b2.path }), null);
});
