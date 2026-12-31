import { readFileSync } from "node:fs";
import { expect, test, type Page } from "@playwright/test";
import type { BookDetail, BundleEntry, Job, ValidateResult } from "../src/lib/api/types.ts";
import { installApi } from "./helpers.ts";

const API = "http://127.0.0.1:8137";
const CORS = {
  "Access-Control-Allow-Origin": "http://localhost:1420",
  "Access-Control-Allow-Headers": "X-Auloud-Token, Content-Type, Last-Event-ID",
  "Access-Control-Allow-Methods": "GET, POST, PUT, PATCH, DELETE",
  Vary: "Origin",
};

const fixture = (name: string) => JSON.parse(readFileSync(new URL("./fixtures/" + name, import.meta.url), "utf8"));

function makeBundle(overrides: Partial<BundleEntry> = {}): BundleEntry {
  return {
    id: "bundle-range-1",
    path: "bundles/book-alice-ch1",
    revision: "rev-range-1",
    chapters: 1,
    source_start: 1,
    source_end: 1,
    duration_ms: 120000,
    validation_status: "verified",
    valid: true,
    errors: [],
    ...overrides,
  };
}

function makeJob(overrides: Partial<Job> = {}): Job {
  return {
    ...fixture("build-job.json"),
    id: "job-handoff-1",
    book_id: "book-alice",
    kind: "build",
    state: "running",
    exit: null,
    error: null,
    bundle_id: "bundle-range-1",
    bundle_revision: "rev-range-1",
    ...overrides,
  };
}

function makeDetail(bookId: string, overrides: Partial<BookDetail> = {}): BookDetail {
  return {
    ...fixture("book-detail.json"),
    id: bookId,
    speech_review: [],
    ...overrides,
  };
}

interface HandoffHarness {
  setJobs(next: Job[]): void;
  setDetail(next: BookDetail | { status: number; body: unknown }): void;
  setValidate(next: ValidateResult | { status: number; body: unknown }): void;
  setNextBuildJobId(id: string): void;
  holdValidate(): Promise<void>;
  releaseValidate(): void;
  validateCount(): number;
  detailCount(): number;
  receiptCount(): number;
}

async function setupHandoff(
  page: Page,
  initial: {
    jobs?: Job[];
    detail?: BookDetail;
    mobyDetail?: BookDetail;
    validate?: ValidateResult | { status: number; body: unknown };
    buildJobId?: string;
  } = {},
): Promise<HandoffHarness> {
  let jobs: Job[] = initial.jobs ?? [];
  let aliceDetail: BookDetail | { status: number; body: unknown } = initial.detail ?? makeDetail("book-alice");
  const mobyDetail: BookDetail = initial.mobyDetail ?? makeDetail("book-moby", { title: "Moby-Dick; or, The Whale" });
  let validateAnswer: ValidateResult | { status: number; body: unknown } = initial.validate ?? {
    book_id: "book-alice",
    valid: true,
    validation: [],
    bundles: [makeBundle()],
  };
  let nextBuildJobId = initial.buildJobId ?? "job-handoff-1";
  let validates = 0;
  let details = 0;
  let receipts = 0;
  let validateHold: Promise<void> | null = null;
  let releaseValidateFn: (() => void) | null = null;
  let onValidateHit: (() => void) | null = null;

  await installApi(page, {
    "GET /api/books": "books-list.json",
    "GET /api/books/book-moby": { body: mobyDetail },
    "POST /api/books/book-alice/plan": "plan.json",
    "POST /api/books/book-alice/receipts": { body: { current: true } },
  });

  await page.route(`${API}/api/books/book-alice/build`, async (route) => {
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers: CORS });
    await route.fulfill({
      status: 202,
      headers: CORS,
      contentType: "application/json",
      body: JSON.stringify({ job_id: nextBuildJobId, book_id: "book-alice", state: "queued" }),
    });
  });

  await page.route(`${API}/api/jobs`, async (route) => {
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers: CORS });
    await route.fulfill({ status: 200, headers: CORS, contentType: "application/json", body: JSON.stringify({ jobs }) });
  });

  await page.route(`${API}/api/books/book-alice`, async (route) => {
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers: CORS });
    if (route.request().method() !== "GET") return route.fallback();
    details++;
    if ("status" in aliceDetail) {
      return route.fulfill({
        status: aliceDetail.status,
        headers: CORS,
        contentType: "application/json",
        body: JSON.stringify(aliceDetail.body),
      });
    }
    return route.fulfill({ status: 200, headers: CORS, contentType: "application/json", body: JSON.stringify(aliceDetail) });
  });

  await page.route(`${API}/api/books/book-alice/validate`, async (route) => {
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers: CORS });
    validates++;
    onValidateHit?.();
    if (validateHold) await validateHold;
    if ("status" in validateAnswer) {
      return route.fulfill({
        status: validateAnswer.status,
        headers: CORS,
        contentType: "application/json",
        body: JSON.stringify(validateAnswer.body),
      });
    }
    return route.fulfill({ status: 200, headers: CORS, contentType: "application/json", body: JSON.stringify(validateAnswer) });
  });

  await page.route(`${API}/api/books/book-alice/receipts`, async (route) => {
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers: CORS });
    receipts++;
    return route.fulfill({ status: 200, headers: CORS, contentType: "application/json", body: JSON.stringify({ current: true }) });
  });

  await page.goto("/");
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).click();
  await page.getByRole("navigation", { name: "Screens" }).getByRole("button", { name: "Make audio" }).click();
  await expect(page.getByRole("region", { name: "Make audio" })).toBeVisible();

  return {
    setJobs(next) { jobs = next; },
    setDetail(next) { aliceDetail = next; },
    setValidate(next) { validateAnswer = next; },
    setNextBuildJobId(id) { nextBuildJobId = id; },
    holdValidate() {
      validateHold = new Promise<void>((resolve) => { releaseValidateFn = resolve; });
      return new Promise<void>((resolve) => { onValidateHit = resolve; });
    },
    releaseValidate() {
      releaseValidateFn?.();
      validateHold = null;
      releaseValidateFn = null;
    },
    validateCount: () => validates,
    detailCount: () => details,
    receiptCount: () => receipts,
  };
}

test("clean done validates exact id/revision, checks fresh detail, opens Send with exact export preselected, clears stale credentials, and never auto-sends", async ({ page }) => {
  const fullBundle = makeBundle({
    id: "bundle-full",
    path: "bundles/book-alice-full",
    revision: "rev-full",
    chapters: 2,
    source_start: 1,
    source_end: 2,
  });
  const rangeBundle = makeBundle({
    id: "bundle-range-1",
    path: "bundles/book-alice-ch1",
    revision: "rev-range-1",
    chapters: 1,
    source_start: 1,
    source_end: 1,
  });
  const olderDone = makeJob({
    id: "job-old-done",
    state: "done",
    exit: 0,
    bundle_id: fullBundle.id,
    bundle_revision: fullBundle.revision,
  });

  const harness = await setupHandoff(page, {
    jobs: [olderDone],
    detail: makeDetail("book-alice", { bundles: [fullBundle] }),
    validate: { book_id: "book-alice", valid: true, validation: [], bundles: [fullBundle, rangeBundle] },
    buildJobId: "job-new-1",
  });

  // Visit Send first and enter stale credentials so we prove handoff clears them.
  await page.getByRole("navigation", { name: "Screens" }).getByRole("button", { name: "Send to tablet" }).click();
  const send = page.getByRole("region", { name: "Send to tablet" });
  await send.getByLabel("Tablet address").fill("192.168.1.9");
  await send.getByRole("checkbox", { name: /checked this address/ }).check();
  await send.getByLabel("Pairing code").fill("654321");

  // Return to Make audio; Open Send when ready is opt-in (unchecked by default).
  await page.getByRole("navigation", { name: "Screens" }).getByRole("button", { name: "Make audio" }).click();
  const render = page.getByRole("region", { name: "Make audio" });
  const optIn = render.getByRole("checkbox", { name: "Open Send when ready" });
  await expect(optIn).not.toBeChecked();

  // Checking the box alone must not trigger for an older already-done job.
  await optIn.check();
  expect(harness.validateCount()).toBe(0);

  // Queue the new build; running new job + done older job must wait for the queued job id only.
  harness.setJobs([makeJob({ id: "job-new-1", state: "running" }), olderDone]);
  await render.getByRole("button", { name: "Make audio" }).click();
  await expect(render.getByRole("status")).toContainText("Audio queued");
  await page.waitForResponse((res) => res.url().endsWith("/api/jobs"));
  expect(harness.validateCount()).toBe(0);
  await expect(render).toBeVisible();

  // Now finish the tracked job cleanly and make the fresh detail return both bundles with empty speech_review.
  const detailsBefore = harness.detailCount();
  harness.setDetail(makeDetail("book-alice", { bundles: [fullBundle, rangeBundle], speech_review: [] }));
  harness.setJobs([
    makeJob({
      id: "job-new-1",
      state: "done",
      exit: 0,
      bundle_id: rangeBundle.id,
      bundle_revision: rangeBundle.revision,
    }),
    olderDone,
  ]);

  await expect(send).toBeVisible({ timeout: 7000 });
  expect(harness.validateCount()).toBe(1);
  expect(harness.detailCount()).toBeGreaterThan(detailsBefore);

  // Exact newly built range export is preselected (not the first full bundle).
  await expect(send.getByLabel("Audiobook")).toHaveValue(rangeBundle.path);
  // Stale pairing code and address confirmation are cleared.
  await expect(send.getByLabel("Pairing code")).toHaveValue("");
  await expect(send.getByRole("checkbox", { name: /checked this address/ })).not.toBeChecked();
  // Never auto-sends.
  expect(await page.evaluate(() => (globalThis as { __sendCalls?: number }).__sendCalls ?? 0)).toBe(0);
  expect(harness.receiptCount()).toBe(0);
});

test("unchecking Open Send when ready cancels pending handoff before completion", async ({ page }) => {
  const harness = await setupHandoff(page, { buildJobId: "job-cancel-opt" });
  const render = page.getByRole("region", { name: "Make audio" });
  const optIn = render.getByRole("checkbox", { name: "Open Send when ready" });
  await optIn.check();

  harness.setJobs([makeJob({ id: "job-cancel-opt", state: "running" })]);
  await render.getByRole("button", { name: "Make audio" }).click();
  await expect(render.getByRole("status")).toContainText("Send to tablet will open when this job finishes");

  await optIn.uncheck();
  await expect(render.getByRole("status")).toContainText("Staying on Make audio");

  harness.setJobs([makeJob({ id: "job-cancel-opt", state: "done", exit: 0 })]);
  await page.waitForResponse((res) => res.url().endsWith("/api/jobs"));
  await expect(render).toBeVisible();
  expect(harness.validateCount()).toBe(0);
});

test("blocks and explains review pause (paused exit 3) without calling validate", async ({ page }) => {
  const harness = await setupHandoff(page, { buildJobId: "job-review-pause" });
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByRole("checkbox", { name: "Open Send when ready" }).check();
  harness.setJobs([makeJob({ id: "job-review-pause", state: "running" })]);
  await render.getByRole("button", { name: "Make audio" }).click();

  harness.setJobs([makeJob({ id: "job-review-pause", state: "paused", exit: 3 })]);
  await expect(render.getByRole("status")).toContainText("speech review is required", { timeout: 7000 });
  expect(harness.validateCount()).toBe(0);
  await expect(page.getByRole("region", { name: "Send to tablet" })).toBeHidden();
});

test("blocks and explains pending speech_review on fresh book detail after clean done", async ({ page }) => {
  const harness = await setupHandoff(page, { buildJobId: "job-review-detail" });
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByRole("checkbox", { name: "Open Send when ready" }).check();
  harness.setJobs([makeJob({ id: "job-review-detail", state: "running" })]);
  await render.getByRole("button", { name: "Make audio" }).click();

  harness.setDetail(makeDetail("book-alice", {
    bundles: [makeBundle()],
    speech_review: [{ id: "f1", chapter: 1, sid: 2, text: "Check me", reasons: ["gap"], failure: false, retried: false }],
  }));
  harness.setJobs([makeJob({ id: "job-review-detail", state: "done", exit: 0 })]);

  await expect(render.getByRole("status")).toContainText("speech review items are still pending", { timeout: 7000 });
  expect(harness.validateCount()).toBe(1);
  await expect(page.getByRole("region", { name: "Send to tablet" })).toBeHidden();
});

test("blocks and explains missing, stale, and invalid exports", async ({ page }) => {
  // 1) Missing export in validate response
  const harness = await setupHandoff(page, {
    buildJobId: "job-missing-1",
    validate: { book_id: "book-alice", valid: false, validation: [], bundles: [] },
  });
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByRole("checkbox", { name: "Open Send when ready" }).check();
  harness.setJobs([makeJob({ id: "job-missing-1", state: "running" })]);
  await render.getByRole("button", { name: "Make audio" }).click();

  harness.setJobs([makeJob({ id: "job-missing-1", state: "done", exit: 0 })]);
  await expect(render.getByRole("status")).toContainText("finished export is missing", { timeout: 7000 });
  await expect(page.getByRole("region", { name: "Send to tablet" })).toBeHidden();

  // 2) Stale export revision
  harness.setNextBuildJobId("job-stale-2");
  harness.setValidate({
    book_id: "book-alice",
    valid: true,
    validation: [],
    bundles: [makeBundle({ revision: "rev-different" })],
  });
  harness.setJobs([makeJob({ id: "job-stale-2", state: "running" })]);
  await render.getByRole("button", { name: "Make audio" }).click();
  harness.setJobs([makeJob({ id: "job-stale-2", state: "done", exit: 0 })]);
  await expect(render.getByRole("status")).toContainText("export is stale", { timeout: 7000 });

  // 3) Invalid export with matching id and revision
  harness.setNextBuildJobId("job-invalid-3");
  harness.setValidate({
    book_id: "book-alice",
    valid: false,
    validation: [],
    bundles: [makeBundle({ valid: false, validation_status: "invalid" })],
  });
  harness.setJobs([makeJob({ id: "job-invalid-3", state: "running" })]);
  await render.getByRole("button", { name: "Make audio" }).click();
  harness.setJobs([makeJob({ id: "job-invalid-3", state: "done", exit: 0 })]);
  await expect(render.getByRole("status")).toContainText("failed validation checks", { timeout: 7000 });
});

test("blocks and explains job failure and validation/detail errors", async ({ page }) => {
  const harness = await setupHandoff(page, { buildJobId: "job-err-1" });
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByRole("checkbox", { name: "Open Send when ready" }).check();

  // 1) Failed build job
  harness.setJobs([makeJob({ id: "job-err-1", state: "running" })]);
  await render.getByRole("button", { name: "Make audio" }).click();
  harness.setJobs([
    makeJob({
      id: "job-err-1",
      state: "failed",
      error: { file: "build", rule: "synth", message: "engine crashed" },
    }),
  ]);
  await expect(render.getByRole("status")).toContainText("engine crashed", { timeout: 7000 });
  expect(harness.validateCount()).toBe(0);

  // 2) Validate endpoint error
  harness.setNextBuildJobId("job-err-2");
  harness.setValidate({ status: 500, body: { file: "validate", rule: "internal", message: "validator offline" } });
  harness.setJobs([makeJob({ id: "job-err-2", state: "running" })]);
  await render.getByRole("button", { name: "Make audio" }).click();
  harness.setJobs([makeJob({ id: "job-err-2", state: "done", exit: 0 })]);
  await expect(render.getByRole("status")).toContainText("validator offline", { timeout: 7000 });

  // 3) Fresh book detail error after validate succeeds
  harness.setNextBuildJobId("job-err-3");
  harness.setValidate({ book_id: "book-alice", valid: true, validation: [], bundles: [makeBundle()] });
  harness.setDetail({ status: 500, body: { file: "books", rule: "internal", message: "detail read failed" } });
  harness.setJobs([makeJob({ id: "job-err-3", state: "running" })]);
  await render.getByRole("button", { name: "Make audio" }).click();
  harness.setJobs([makeJob({ id: "job-err-3", state: "done", exit: 0 })]);
  await expect(render.getByRole("status")).toContainText("detail read failed", { timeout: 7000 });

  // 4) Missing bundle_id / bundle_revision on done job
  harness.setDetail(makeDetail("book-alice"));
  harness.setNextBuildJobId("job-err-4");
  harness.setJobs([makeJob({ id: "job-err-4", state: "running" })]);
  await render.getByRole("button", { name: "Make audio" }).click();
  harness.setJobs([makeJob({ id: "job-err-4", state: "done", exit: 0, bundle_id: null, bundle_revision: null })]);
  await expect(render.getByRole("status")).toContainText("export ID and revision", { timeout: 7000 });
});

test("blocks and explains changed book during build and while validation is in flight", async ({ page }) => {
  const harness = await setupHandoff(page, { buildJobId: "job-book-switch-1" });
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByRole("checkbox", { name: "Open Send when ready" }).check();
  harness.setJobs([makeJob({ id: "job-book-switch-1", state: "running" })]);
  await render.getByRole("button", { name: "Make audio" }).click();

  // Switch active book while job is still running.
  await page.getByLabel("Active book").selectOption("book-moby");
  await expect(page.getByText(/Did not open Send to tablet because the active book changed/)).toBeVisible();
  harness.setJobs([makeJob({ id: "job-book-switch-1", state: "done", exit: 0 })]);
  await page.waitForResponse((res) => res.url().endsWith("/api/jobs"));
  expect(harness.validateCount()).toBe(0);
  await expect(page.getByRole("region", { name: "Send to tablet" })).toBeHidden();

  // Switch back to Alice, start again, and switch book while POST /validate is in flight.
  await page.getByLabel("Active book").selectOption("book-alice");
  await expect(render).toBeVisible();
  await render.getByRole("checkbox", { name: "Open Send when ready" }).check();
  harness.setNextBuildJobId("job-book-switch-2");
  harness.setJobs([makeJob({ id: "job-book-switch-2", state: "running" })]);
  await render.getByRole("button", { name: "Make audio" }).click();

  const validateStarted = harness.holdValidate();
  harness.setDetail(makeDetail("book-alice", { bundles: [makeBundle()] }));
  harness.setJobs([makeJob({ id: "job-book-switch-2", state: "done", exit: 0 })]);
  await validateStarted;

  await page.getByLabel("Active book").selectOption("book-moby");
  harness.releaseValidate();
  await expect(page.getByText(/Did not open Send to tablet because the active book changed/)).toBeVisible();
  await expect(page.getByRole("region", { name: "Send to tablet" })).toBeHidden();
});
