import { expect, test } from "@playwright/test";
import type { Job } from "../src/lib/api/types.ts";
import { installApi } from "./helpers.ts";
import { readFileSync } from "node:fs";

const fx = (name: string) => JSON.parse(readFileSync(new URL(`./fixtures/${name}`, import.meta.url), "utf8"));
const job = (id: string, state: string, over: Record<string, unknown> = {}) => ({ ...fx("job-paused.json"), id, state, ...over });
const jobsAnswer = (...jobs: unknown[]) => ({ body: { jobs } });

test("tray lists live jobs with counts and RTF, history behind a toggle", async ({ page }) => {
  await installApi(page, {
    "GET /api/books": "books-list.json",
    "GET /api/jobs": jobsAnswer(job("job-run", "running", { book_id: "book-draft" }), job("job-old", "done"), job("job-bad", "failed", { error: { file: "", rule: "render", message: "boom" } })),
  });
  await page.goto("/");
  const tray = page.getByRole("region", { name: /^Jobs/ });
  await expect(tray.getByRole("heading", { name: "Jobs (1)" })).toBeVisible();
  const live = tray.getByRole("list", { name: "Running jobs" }).getByRole("listitem");
  await expect(live).toHaveCount(1);
  await expect(live).toContainText("25 sentences (12 reused)");
  await expect(live.getByText("RTF 3.8x")).toBeHidden();
  await live.getByText("Technical details").press("Enter");
  await expect(live.getByText("RTF 3.8x")).toBeVisible();
  await expect(live).toContainText("Elapsed 28s");
  await expect(tray.getByRole("list", { name: "Job history" })).toHaveCount(0);
  await tray.getByRole("button", { name: "History (2)" }).click();
  const hist = tray.getByRole("list", { name: "Job history" });
  await expect(hist.getByRole("listitem")).toHaveCount(2);
  await expect(hist.getByRole("alert")).toContainText("Error render: boom");
  await expect(hist.getByRole("button", { name: /^Pause|^Cancel job/ })).toHaveCount(0);
  await expect(hist.getByRole("button", { name: /^Resume/ })).toHaveCount(1); // only the failed job resumes
  await page.screenshot({ path: "tests/screenshots/jobs.png" });
});

test("Jobs shows the active render backend and keeps the fallback reason after completion", async ({ page }) => {
  const build: Job = job("job-render", "running", {
    device: "cuda",
    render_backend: { engine: "rust", workers: 2, threads: 3, reason: "" },
  });
  await installApi(page, { "GET /api/jobs": jobsAnswer(build) });
  await page.goto("/");
  await page.getByRole("button", { name: "Jobs", exact: true }).click();
  const live = page.getByRole("list", { name: "Running jobs" });
  await live.getByText("Technical details").click();
  await expect(live).toContainText("Rust backend · 2 workers · 3 threads per worker");

  build.state = "done";
  build.render_backend = { engine: "python", workers: 1, threads: 1, reason: "Rust worker failed to start" };
  const history = page.getByRole("list", { name: "Job history" });
  await history.getByText("Technical details").click();
  await expect(history).toContainText("Python backend · 1 worker · 1 thread per worker");
  await expect(history).toContainText("Rust worker failed to start");
  await expect(live.getByRole("listitem")).toHaveCount(0);
});

test("a pending book scan leaves the running job controls available", async ({ page }) => {
  await installApi(page, { "GET /api/jobs": jobsAnswer(job("job-live", "running")) });
  let finishScan!: () => void;
  const pending = new Promise<void>((resolve) => { finishScan = resolve; });
  await page.route("http://127.0.0.1:8137/api/books", async (route) => {
    await pending;
    await route.fulfill({ json: { books: [] } });
  });
  try {
    await page.goto("/");
    await expect(page.getByRole("button", { name: /^Pause job/ })).toBeEnabled();
  } finally {
    finishScan();
  }
});

test("Pause then Resume post to the job and show the control keyboard-only", async ({ page }) => {
  let state = "running";
  await installApi(page, { "POST /api/jobs/job-a/pause": "job-paused.json", "POST /api/jobs/job-a/resume": "job-resumed.json" });
  const calls: string[] = [];
  page.on("request", (req) => {
    if (req.method() === "POST") {
      calls.push(new URL(req.url()).pathname + ":" + req.headers()["x-auloud-token"]);
      state = req.url().endsWith("/pause") ? "paused" : "running";
    }
  });
  await page.route("http://127.0.0.1:8137/api/jobs", async (route) => {
    const cors = { "Access-Control-Allow-Origin": route.request().headers()["origin"] ?? "*" };
    if (route.request().method() !== "GET") return route.fallback();
    return route.fulfill({ status: 200, headers: cors, contentType: "application/json", body: JSON.stringify({ jobs: [job("job-a", state)] }) });
  });
  await page.goto("/");
  const pause = page.getByRole("button", { name: /^Pause job/ });
  await pause.focus();
  await page.keyboard.press("Enter");
  const resume = page.getByRole("button", { name: /^Resume job/ });
  await expect(resume).toBeVisible();
  await expect(page.getByRole("status").filter({ hasText: "Pausing" })).toBeVisible();
  await resume.focus();
  await page.keyboard.press("Enter");
  await expect(page.getByRole("button", { name: /^Pause job/ })).toBeVisible();
  expect(calls).toEqual(["/api/jobs/job-a/pause:test-token", "/api/jobs/job-a/resume:test-token"]);
});

test("Cancel posts the cancel for a queued job", async ({ page }) => {
  await installApi(page, { "GET /api/jobs": jobsAnswer(job("job-q", "queued")), "POST /api/jobs/job-q/cancel": "job-cancelled.json" });
  const posts: string[] = [];
  page.on("request", (req) => req.method() === "POST" && posts.push(new URL(req.url()).pathname));
  await page.goto("/");
  await page.getByRole("button", { name: /^Cancel job/ }).click();
  await expect(page.getByRole("status").filter({ hasText: "Cancelled the job" })).toBeVisible();
  expect(posts).toEqual(["/api/jobs/job-q/cancel"]);
});

const closeRequest = (page: import("@playwright/test").Page) => page.evaluate(() => window.dispatchEvent(new Event("auloud:close-requested")));
const quits = (page: import("@playwright/test").Page) => page.evaluate(() => (globalThis as { __quitCalls?: number }).__quitCalls ?? 0);

test("quit guard: live jobs ask first; Esc stays; only Quit confirms", async ({ page }) => {
  await installApi(page, { "GET /api/jobs": jobsAnswer(job("job-run", "running")) });
  await page.goto("/");
  await expect(page.getByRole("heading", { name: "Jobs (1)" })).toBeVisible();
  await closeRequest(page);
  const dialog = page.getByRole("dialog", { name: "Quit with running jobs?" });
  await expect(dialog).toContainText("Audio jobs keep running after Scribe closes");
  await expect(dialog.getByRole("button", { name: "Stay" })).toBeFocused();
  await page.screenshot({ path: "tests/screenshots/jobs-quit.png" });
  expect(await quits(page)).toBe(0);
  await page.keyboard.press("Escape");
  await expect(dialog).toHaveCount(0);
  expect(await quits(page)).toBe(0);
  await closeRequest(page);
  await expect(dialog).toBeVisible();
  await closeRequest(page);
  expect(await quits(page)).toBe(0);
  await dialog.getByRole("button", { name: "Quit" }).click();
  await expect.poll(() => quits(page)).toBe(1);
});

test("quit guard: no live jobs quits at once", async ({ page }) => {
  await installApi(page, { "GET /api/jobs": jobsAnswer(job("job-old", "done")) });
  await page.goto("/");
  await expect(page.getByRole("heading", { name: "Jobs (0)" })).toBeVisible();
  await closeRequest(page);
  await expect.poll(() => quits(page)).toBe(1);
  await expect(page.getByRole("dialog")).toHaveCount(0);
});

test("navigation: Tab order reaches Jobs, Enter opens the full list", async ({ page }) => {
  await installApi(page, {
    "GET /api/books": "books-list.json",
    "GET /api/jobs": jobsAnswer(job("job-run", "running"), job("job-old", "done")),
  });
  await page.goto("/");
  const nav = page.getByRole("navigation", { name: "Screens" });
  await expect(nav.getByRole("button", { name: "Books" })).toHaveAttribute("aria-current", "page");
  await nav.getByRole("button", { name: "Books" }).focus();
  const jobs = nav.getByRole("button", { name: "Jobs" });
  for (let i = 0; i < 15 && !(await jobs.evaluate(el => el === document.activeElement)); i++) {
    await page.keyboard.press("Tab");
  }
  await expect(jobs).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(nav.getByRole("button", { name: "Jobs" })).toHaveAttribute("aria-current", "page");
  await expect(page.getByRole("list", { name: "Books" })).toHaveCount(0);
  await expect(page.getByRole("list", { name: "Running jobs" }).getByRole("listitem")).toHaveCount(1);
  await expect(page.getByRole("list", { name: "Job history" }).getByRole("listitem")).toHaveCount(1);
  await expect(page.getByRole("button", { name: /^History/ })).toHaveCount(0);
  await page.screenshot({ path: "tests/screenshots/jobs-screen.png" });
});

test("a failed poll shows Jobs unavailable instead of stale rows, then recovers", async ({ page }) => {
  let fail = false;
  await installApi(page);
  await page.route("http://127.0.0.1:8137/api/jobs", async (route) => {
    const cors = { "Access-Control-Allow-Origin": route.request().headers()["origin"] ?? "*" };
    if (fail) return route.fulfill({ status: 500, headers: cors, contentType: "application/json", body: JSON.stringify({ detail: "down" }) });
    return route.fulfill({ status: 200, headers: cors, contentType: "application/json", body: JSON.stringify({ jobs: [job("job-run", "running")] }) });
  });
  await page.goto("/");
  await expect(page.getByRole("list", { name: "Running jobs" }).getByRole("listitem")).toHaveCount(1);
  fail = true;
  await expect(page.getByRole("status").filter({ hasText: "Jobs unavailable" })).toBeVisible({ timeout: 6000 });
  await expect(page.getByRole("list", { name: "Running jobs" })).toHaveCount(0);
  fail = false;
  await expect(page.getByRole("status").filter({ hasText: "Jobs unavailable" })).toHaveCount(0, { timeout: 6000 });
  await expect(page.getByRole("list", { name: "Running jobs" }).getByRole("listitem")).toHaveCount(1);
});

test("quit dialog is modal: Tab stays inside it", async ({ page }) => {
  await installApi(page, { "GET /api/jobs": jobsAnswer(job("job-run", "running")) });
  await page.goto("/");
  await expect(page.getByRole("heading", { name: "Jobs (1)" })).toBeVisible();
  await closeRequest(page);
  const dialog = page.getByRole("dialog", { name: "Quit with running jobs?" });
  await expect(dialog.getByRole("button", { name: "Stay" })).toBeFocused();
  for (let i = 0; i < 4; i++) {
    await page.keyboard.press("Tab");
    // Focus may leave to the browser chrome (body), but never lands on a control behind the modal.
    expect(await page.evaluate(() => document.activeElement === document.body || !!document.activeElement?.closest("dialog"))).toBe(true);
  }
});

test("samples and transfers have cancel but no render controls or metrics", async ({ page }) => {
  await installApi(page, { "GET /api/jobs": jobsAnswer(
    job("sample", "running", { kind: "voices-sample" }),
    job("copy", "running", { kind: "transfer" }),
  ) });
  await page.goto("/");
  const rows = page.getByRole("list", { name: "Running jobs" });
  await expect(rows.getByRole("button", { name: /^Cancel/ })).toHaveCount(2);
  await expect(rows.getByRole("button", { name: /^Pause/ })).toHaveCount(0);
  await expect(rows).not.toContainText("sentences");
});
