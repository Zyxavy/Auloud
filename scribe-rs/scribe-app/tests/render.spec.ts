import { readFileSync } from "node:fs";
import { expect, test, type Page } from "@playwright/test";
import { installApi, silentMp3, silentWav, type Answer } from "./helpers.ts";

const API = "http://127.0.0.1:8137";
const CORS = {
  "Access-Control-Allow-Origin": "http://localhost:1420",
  "Access-Control-Allow-Headers": "X-Auloud-Token, Content-Type, Last-Event-ID",
  "Access-Control-Allow-Methods": "GET, POST, PUT, PATCH, DELETE",
  Vary: "Origin",
};

function makeBuildJob(id: string, bookId: string, state: string) {
  const base = JSON.parse(readFileSync(new URL("./fixtures/build-job.json", import.meta.url), "utf8"));
  return { ...base, id, book_id: bookId, state };
}

const overrides = {
  "GET /api/books": "books-list.json",
  "GET /api/books/book-alice": "book-detail.json",
  "GET /api/books/book-alice/cast": "cast.json",
  "GET /api/books/book-alice/quotes": "quotes.json",
  "GET /api/cast/voices": "voices-kokoro.json",
  "POST /api/books/book-alice/plan": "plan.json",
  "POST /api/books/book-alice/build": "build-queued.json",
};

async function open(page: Page, extra: Record<string, Answer> = {}) {
  await installApi(page, { ...overrides, ...extra });
  await page.goto("/");
  await selectBook(page);
}

async function selectBook(page: Page, title = "Alice's Adventures in Wonderland") {
  await page.getByRole("button", { name: title, exact: true }).press("Enter");
  await page.getByRole("navigation", { name: "Screens" }).getByRole("button", { name: "Make audio" }).press("Enter");
  await expect(page.getByRole("region", { name: "Make audio" })).toBeVisible();
}

test("one action checks and queues the whole book with options collapsed", async ({ page }) => {
  const requests: unknown[] = [];
  page.on("request", req => {
    if (req.method() === "POST" && /\/(plan|build)$/.test(req.url())) requests.push([req.url().split("/").pop(), req.postDataJSON()]);
  });
  await open(page);
  const render = page.getByRole("region", { name: "Make audio" });
  await expect(render).toContainText("Whole book");
  await expect(render.getByRole("group", { name: "Mode" })).toBeHidden();
  await render.getByRole("button", { name: "Make audio" }).click();
  await expect(render.getByRole("status")).toContainText("Audio queued");
  expect(requests).toEqual([["plan", { device: "auto" }], ["build", { device: "auto" }]]);
});

test("preflight errors prevent queueing", async ({ page }) => {
  await open(page, { "POST /api/books/book-alice/plan": { status: 400, body: { message: "Invalid selection" } } });
  const builds: string[] = [];
  page.on("request", req => { if (req.method() === "POST" && req.url().endsWith("/build")) builds.push(req.url()); });
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByRole("button", { name: "Make audio" }).click();
  await expect(render.getByRole("status")).toContainText("Invalid selection");
  expect(builds).toEqual([]);
});

test("keyboard only: pick a chapter and queue audio", async ({ page }) => {
  await open(page);
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByText("Customize", { exact: true }).press("Enter");
  await render.getByRole("checkbox", { name: /^1\. The Amber Lamp/ }).focus();
  await page.keyboard.press("Space");
  await render.getByRole("button", { name: "Make audio" }).press("Enter");
  await expect(render.getByRole("status")).toContainText("Audio queued");
  await expect(render.getByLabel("Plan")).toContainText("Chapters: 1 chapter to make");
  await expect(render.getByLabel("Plan")).toContainText("Estimate available");
  await expect(render.locator("pre")).toHaveCount(0);
});

test("typing a range clears the boxes and the plan", async ({ page }) => {
  await open(page);
  await page.getByText("Customize", { exact: true }).press("Enter");
  const render = page.getByRole("region", { name: "Make audio" });
  const box = render.getByRole("checkbox", { name: /^1\. The Amber Lamp/ });
  await box.check();
  await render.getByRole("button", { name: "Make audio" }).click();
  await expect(render.getByText(/Audio queued/)).toBeVisible();
  await expect(render.getByLabel("Plan")).toBeVisible();
  await render.getByRole("textbox", { name: "Chapters (range)" }).fill("2");
  await expect(box).not.toBeChecked();
  await expect(render.getByLabel("Plan")).toBeHidden();
  await box.check();
  await expect(render.getByRole("textbox", { name: "Chapters (range)" })).toHaveValue("");
});

test("switching tabs keeps the book and render plan; a device change clears the plan", async ({ page }) => {
  await open(page);
  await page.getByText("Customize", { exact: true }).press("Enter");
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByRole("checkbox", { name: /^1\. The Amber Lamp/ }).check();
  await render.getByRole("button", { name: "Make audio" }).click();
  await expect(render.getByText(/Audio queued/)).toBeVisible();
  await expect(render.getByLabel("Plan")).toBeVisible();
  await page.getByRole("button", { name: "Jobs", exact: true }).click();
  await expect(render).toBeHidden();
  await page.getByRole("navigation").getByRole("button", { name: "Make audio" }).click();
  await expect(render.getByRole("checkbox", { name: /^1\. The Amber Lamp/ })).toBeChecked();
  await expect(render.getByLabel("Plan")).toBeVisible();
  await render.getByRole("radio", { name: "CPU", exact: true }).check();
  await expect(render.getByLabel("Plan")).toBeHidden();
});

test("the Pages field shows only for a PDF", async ({ page }) => {
  await open(page);
  await page.getByText("Customize", { exact: true }).press("Enter");
  await expect(page.getByRole("textbox", { name: "Pages" })).toBeHidden();
});

test("a double click on Make audio posts one build", async ({ page }) => {
  let builds = 0;
  page.on("request", (req) => {
    if (req.method() === "POST" && req.url().endsWith("/build")) builds++;
  });
  await open(page);
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByRole("button", { name: "Make audio" }).dblclick();
  await expect(render.getByRole("status")).toContainText("Audio queued");
  expect(builds).toBe(1);
});

test("a failed settings load shows an error instead of loading forever", async ({ page }) => {
  await open(page, { "GET /api/settings": { status: 500, body: { file: "settings", rule: "boom", message: "no settings" } } });
  const render = page.getByRole("region", { name: "Make audio" });
  await expect(render.getByRole("status")).toContainText("Could not load settings");
  await expect(render.getByText("keep-awake: loading")).toBeHidden();
});

test("a PDF book shows Pages and sends pages", async ({ page }) => {
  let body = "";
  page.on("request", (req) => {
    if (req.method() === "POST" && req.url().endsWith("/plan")) body = req.postData() ?? "";
  });
  await installApi(page, { ...overrides, "GET /api/books/book-moby": "book-detail.json", "POST /api/books/book-moby/plan": "plan.json", "POST /api/books/book-moby/build": "build-queued.json" });
  await page.goto("/");
  await selectBook(page, "Moby-Dick; or, The Whale");
  await page.getByText("Customize", { exact: true }).press("Enter");
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByRole("textbox", { name: "Pages" }).fill("5-6");
  await render.getByRole("button", { name: "Make audio" }).click();
  await expect(render.getByText(/Audio queued/)).toBeVisible();
  await expect(render.getByLabel("Plan")).toBeVisible();
  expect(JSON.parse(body)).toEqual({ device: "auto", pages: "5-6" });
});

test("reviews a source sentence and queues only one retry", async ({ page }) => {
  const detail = JSON.parse(readFileSync(new URL("./fixtures/book-detail.json", import.meta.url), "utf8"));
  const warning = { id: "a", chapter: 207, sid: 3, text: "The bell rang.", failure: false, retried: false, reasons: ["gap"] };
  detail.speech_review = [warning, { ...warning, id: "b", sid: 4, failure: true, retried: true, reasons: ["synthesis_failed"] }];
  const path = "/api/books/book-alice/speech/";
  await open(page, {
    "GET /api/books/book-alice": { body: detail },
    ["POST " + path + "a/retry"]: { body: [] },
    ["POST " + path + "b/accept"]: { body: [] },
  });
  const review = page.getByRole("region", { name: /Review speech/ });
  const make = page.getByRole("region", { name: "Make audio" }).getByRole("button", { name: "Make audio" });
  await expect(make).toBeDisabled();
  await expect(review).toContainText("Chapter 207, sentence 3");
  await expect(review).toContainText("Long gap");
  await expect(review.getByRole("button", { name: "Listen" })).toHaveCount(2);
  await expect(review.getByText("Retry sentence")).toHaveCount(1);
  await review.getByText("Retry sentence").click();
  await expect(review).toContainText("Retry queued");
  await expect(make).toBeDisabled();
  await expect(review).toContainText("Speech missing");
  await review.getByText("Accept silence").click();
  await expect(review).toContainText("Take accepted");
  await expect(make).toBeEnabled();
});

test("build modes send mode and optional continue position only on build POST", async ({ page }) => {
  const plans: Record<string, unknown>[] = [];
  const builds: Record<string, unknown>[] = [];
  page.on("request", (req) => {
    if (req.method() !== "POST") return;
    if (req.url().endsWith("/plan")) plans.push(JSON.parse(req.postData() ?? "{}"));
    if (req.url().endsWith("/build")) builds.push(JSON.parse(req.postData() ?? "{}"));
  });
  await open(page);
  await page.getByText("Customize", { exact: true }).press("Enter");
  const render = page.getByRole("region", { name: "Make audio" });
  await expect(render.getByRole("radio", { name: "Maximum throughput" })).toBeChecked();

  // Listen now: plan unchanged, build sends mode: "listen".
  await render.getByRole("checkbox", { name: /^1\. The Amber Lamp/ }).check();
  await render.getByRole("radio", { name: "Listen now" }).check();
  await render.getByRole("button", { name: "Make audio" }).click();
  await expect(render.getByRole("status")).toContainText("Audio queued");

  // Continue reading: invalid position blocks build POST; blank omits position; positive int sends position.
  await render.getByRole("radio", { name: "Continue reading" }).check();
  const posInput = render.getByRole("textbox", { name: /Start from chapter/ });
  await posInput.fill("0");
  await render.getByRole("button", { name: "Make audio" }).click();
  await expect(render.getByRole("status")).toContainText("positive whole number");
  expect(builds).toHaveLength(1);

  await posInput.fill("");
  await render.getByRole("button", { name: "Make audio" }).click();
  await expect(render.getByRole("status")).toContainText("Audio queued");

  await posInput.fill("2");
  await render.getByRole("button", { name: "Make audio" }).click();
  await expect(render.getByRole("status")).toContainText("Audio queued");

  expect(plans).toEqual([
    { device: "auto", chapters: "1" },
    { device: "auto", chapters: "1" },
    { device: "auto", chapters: "1" },
  ]);
  expect(builds).toEqual([
    { device: "auto", chapters: "1", mode: "listen" },
    { device: "auto", chapters: "1", mode: "continue" },
    { device: "auto", chapters: "1", mode: "continue", position: 2 },
  ]);
});

test("reopen shows chapters in priority order, plays ready MP3 with play/pause/seek, and avoids refresh reset or poll overlap", async ({ page }) => {
  const job = makeBuildJob("job-live-1", "book-alice", "running");
  let chaptersPollCount = 0;
  let inFlightChaptersPolls = 0;
  let maxConcurrentPolls = 0;
  let listenRequests = 0;
  let listenToken = "";
  let chapterPayload: { chapters: { chapter: number; state: string }[] } = { chapters: [] };

  await installApi(page, {
    ...overrides,
    "GET /api/jobs": { body: { jobs: [job] } },
  });

  await page.route(`${API}/api/jobs/job-live-1/chapters`, async (route) => {
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers: CORS });
    chaptersPollCount++;
    inFlightChaptersPolls++;
    maxConcurrentPolls = Math.max(maxConcurrentPolls, inFlightChaptersPolls);
    // Delay the first poll slightly to prove sequential polling never overlaps.
    if (chaptersPollCount === 1) await new Promise((r) => setTimeout(r, 150));
    inFlightChaptersPolls--;
    await route.fulfill({
      status: 200,
      headers: CORS,
      contentType: "application/json",
      body: JSON.stringify(chapterPayload),
    });
  });

  await page.route(`${API}/api/jobs/job-live-1/chapters/2/listen`, async (route) => {
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers: CORS });
    listenRequests++;
    listenToken = route.request().headers()["x-auloud-token"] ?? "";
    await route.fulfill({
      status: 200,
      headers: CORS,
      contentType: "audio/mpeg",
      body: silentMp3(80),
    });
  });

  await page.goto("/");
  await selectBook(page);
  const progress = page.getByRole("region", { name: "Chapter progress" });
  await expect(progress).toContainText("Waiting for chapters to start");

  // Server starts reporting chapters in priority order (2 ready, 3 rendering, 1 pending, 4 failed).
  chapterPayload = {
    chapters: [
      { chapter: 2, state: "ready" },
      { chapter: 3, state: "rendering" },
      { chapter: 1, state: "pending" },
      { chapter: 4, state: "failed" },
    ],
  };

  const list = progress.getByRole("list", { name: "Selected chapter progress" });
  await expect(list.getByRole("listitem")).toHaveCount(4);
  const items = await list.getByRole("listitem").allTextContents();
  expect(items[0]).toContain("Chapter 2: The Quiet River");
  expect(items[0]).toContain("ready");
  expect(items[1]).toContain("Chapter 3");
  expect(items[1]).toContain("rendering");
  expect(items[2]).toContain("Chapter 1: The Amber Lamp");
  expect(items[2]).toContain("pending");
  expect(items[3]).toContain("Chapter 4");
  expect(items[3]).toContain("failed");
  // Only ready chapters get a Listen button.
  await expect(list.getByRole("button")).toHaveCount(1);

  // Listen to ready chapter 2.
  await list.getByRole("button", { name: "Listen to chapter 2" }).click();
  const player = progress.getByRole("region", { name: "Chapter audio player" });
  await expect(player).toBeVisible();
  expect(listenRequests).toBe(1);
  expect(listenToken).not.toBe("");

  // Wait for audio metadata so duration > 0, then seek, pause, and resume.
  const slider = player.getByRole("slider", { name: "Seek chapter audio" });
  await expect(slider).toBeEnabled();
  await slider.fill("1");
  await player.getByRole("button", { name: "Pause" }).click();
  await expect(player.getByRole("button", { name: "Play" })).toBeVisible();

  const timeBeforeRefresh = await progress.locator("audio").evaluate((el: HTMLAudioElement) => el.currentTime);
  expect(timeBeforeRefresh).toBeGreaterThanOrEqual(0.9);

  // Trigger another poll where chapter 1 becomes ready while chapter 2 stays ready; playback must not reset.
  const pollsBefore = chaptersPollCount;
  chapterPayload = {
    chapters: [
      { chapter: 2, state: "ready" },
      { chapter: 1, state: "ready" },
      { chapter: 3, state: "rendering" },
      { chapter: 4, state: "failed" },
    ],
  };
  await expect.poll(() => chaptersPollCount, { timeout: 5000 }).toBeGreaterThan(pollsBefore);
  await expect(list.getByRole("button", { name: "Listen to chapter 1" })).toBeVisible();
  const timeAfterRefresh = await progress.locator("audio").evaluate((el: HTMLAudioElement) => el.currentTime);
  expect(timeAfterRefresh).toBeCloseTo(timeBeforeRefresh, 1);
  expect(listenRequests).toBe(1);

  // Resume from paused position without re-fetching.
  await player.getByRole("button", { name: "Play" }).click();
  await expect(player.getByRole("button", { name: "Pause" })).toBeVisible();
  expect(listenRequests).toBe(1);
  expect(maxConcurrentPolls).toBe(1);

  // Recast invalidates chapter 2 (ready disappears) -> obsolete playback stops immediately.
  chapterPayload = {
    chapters: [
      { chapter: 2, state: "pending" },
      { chapter: 1, state: "ready" },
    ],
  };
  await expect(player).toBeHidden({ timeout: 5000 });
  await expect(progress.getByRole("status")).toContainText("Chapter 2 is no longer ready");
});

test("stops obsolete playback on cancel, job change, and book change", async ({ page }) => {
  let jobsPayload = [makeBuildJob("job-a", "book-alice", "paused")];
  let chapterReads = 0;
  const chaptersByJob: Record<string, { chapter: number; state: string }[]> = {
    "job-a": [{ chapter: 1, state: "ready" }],
    "job-b": [{ chapter: 2, state: "ready" }],
  };

  await installApi(page, {
    ...overrides,
    "GET /api/books/book-moby": "book-detail.json",
  });

  await page.route(`${API}/api/jobs`, async (route) => {
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers: CORS });
    await route.fulfill({
      status: 200,
      headers: CORS,
      contentType: "application/json",
      body: JSON.stringify({ jobs: jobsPayload }),
    });
  });

  await page.route(`${API}/api/jobs/*/chapters`, async (route) => {
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers: CORS });
    const id = new URL(route.request().url()).pathname.split("/")[3];
    chapterReads++;
    await route.fulfill({
      status: 200,
      headers: CORS,
      contentType: "application/json",
      body: JSON.stringify({ chapters: chaptersByJob[id] ?? [] }),
    });
  });

  await page.route(`${API}/api/jobs/*/chapters/*/listen`, async (route) => {
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers: CORS });
    await route.fulfill({
      status: 200,
      headers: CORS,
      contentType: "audio/mpeg",
      body: silentMp3(80),
    });
  });

  await page.goto("/");
  await selectBook(page);
  const progress = page.getByRole("region", { name: "Chapter progress" });
  const player = progress.getByRole("region", { name: "Chapter audio player" });

  // Resume/reopen: paused build job is visible and playable.
  await progress.getByRole("button", { name: "Listen to chapter 1" }).click();
  await expect(player).toBeVisible();

  chaptersByJob["job-a"].push({ chapter: 3, state: "ready" });
  jobsPayload = [makeBuildJob("job-a", "book-alice", "done")];
  await page.waitForResponse((response) => response.url().endsWith("/api/jobs"));
  await expect(player).toBeVisible();
  await expect(progress.getByRole("button", { name: "Listen to chapter 3" })).toBeVisible();
  // A chapter read may have started before the terminal jobs response arrived.
  const readsAtCompletion = chapterReads;
  for (let i = 0; i < 3; i++) {
    await page.waitForResponse((response) => response.url().endsWith("/api/jobs"));
  }
  expect(chapterReads).toBeLessThanOrEqual(readsAtCompletion + 1);
  jobsPayload = [makeBuildJob("job-b", "book-alice", "running"), makeBuildJob("job-a", "book-alice", "done")];
  await expect(player).toBeHidden({ timeout: 5000 });
  await expect(progress.getByRole("button", { name: "Listen to chapter 2" })).toBeVisible();

  // Start playback on job-b, then switch books -> playback stops.
  await progress.getByRole("button", { name: "Listen to chapter 2" }).click();
  await expect(player).toBeVisible();
  await page.getByRole("button", { name: "All books" }).click();
  await selectBook(page, "Moby-Dick; or, The Whale");
  await expect(progress).toBeHidden();

  // Switch back to Alice, start playback on job-b, then cancel job-b -> playback stops.
  await page.getByRole("button", { name: "All books" }).click();
  await selectBook(page);
  await progress.getByRole("button", { name: "Listen to chapter 2" }).click();
  await expect(player).toBeVisible();
  jobsPayload = [makeBuildJob("job-b", "book-alice", "cancelled")];
  await expect(progress).toBeHidden({ timeout: 5000 });
});

test("keyboard only: narration panel lazy-loads, checks matches, previews unsaved edits, saves, invalidates plan, and restores via Undo", async ({ page }) => {
  let getCount = 0;
  let savedNarration = {
    profile: "default",
    rules: [{ match: "Cheshire", say: "Chesh-er" }],
    revision: "rev-1",
  };
  const putBodies: unknown[] = [];
  const matchBodies: unknown[] = [];
  const previewBodies: unknown[] = [];
  let revNum = 1;

  await open(page);

  await page.route(`${API}/api/books/book-alice/narration`, async (route) => {
    const req = route.request();
    if (req.method() === "OPTIONS") return route.fulfill({ status: 204, headers: CORS });
    if (req.method() === "GET") {
      getCount++;
      return route.fulfill({
        status: 200,
        headers: CORS,
        contentType: "application/json",
        body: JSON.stringify(savedNarration),
      });
    }
    if (req.method() === "PUT") {
      const body = JSON.parse(req.postData() ?? "{}");
      putBodies.push(body);
      revNum++;
      savedNarration = { profile: body.profile, rules: body.rules, revision: `rev-${revNum}` };
      return route.fulfill({
        status: 200,
        headers: CORS,
        contentType: "application/json",
        body: JSON.stringify(savedNarration),
      });
    }
    return route.fulfill({ status: 405, headers: CORS });
  });

  await page.route(`${API}/api/books/book-alice/narration/matches`, async (route) => {
    const req = route.request();
    if (req.method() === "OPTIONS") return route.fulfill({ status: 204, headers: CORS });
    const body = JSON.parse(req.postData() ?? "{}");
    matchBodies.push(body);
    return route.fulfill({
      status: 200,
      headers: CORS,
      contentType: "application/json",
      body: JSON.stringify({
        counts: body.rules.map((_: unknown, i: number) =>
          i === 0 ? { inside: 2, outside: 3, other_chapters: [2, 5] } : { inside: 1, outside: 0, other_chapters: [] },
        ),
        first_chapter: 1,
      }),
    });
  });

  await page.route(`${API}/api/books/book-alice/narration/preview`, async (route) => {
    const req = route.request();
    if (req.method() === "OPTIONS") return route.fulfill({ status: 204, headers: CORS });
    previewBodies.push(JSON.parse(req.postData() ?? "{}"));
    return route.fulfill({
      status: 200,
      headers: CORS,
      contentType: "audio/wav",
      body: silentWav(),
    });
  });

  await page.getByText("Customize", { exact: true }).press("Enter");
  const render = page.getByRole("region", { name: "Make audio" });
  const toggleBtn = render.getByRole("button", { name: "Narration settings" });

  // Not loaded until opened.
  await expect(toggleBtn).toHaveAttribute("aria-expanded", "false");
  expect(getCount).toBe(0);

  // Queue chapter 1 so we can verify plan invalidation on save.
  await render.getByRole("checkbox", { name: /^1\. The Amber Lamp/ }).check();
  await render.getByRole("button", { name: "Make audio" }).click();
  await expect(render.getByText(/Audio queued/)).toBeVisible();
  await expect(render.getByLabel("Plan")).toBeVisible();

  // Open panel via keyboard.
  await toggleBtn.focus();
  await page.keyboard.press("Enter");
  await expect(toggleBtn).toHaveAttribute("aria-expanded", "true");
  const panel = render.getByRole("region", { name: "Narration settings" });
  await expect(panel.getByRole("radio", { name: "Default" })).toBeChecked();
  await expect(panel.getByRole("radio", { name: "Fast Listening" })).toBeVisible();
  await expect(panel).toContainText("Plain respelling only");
  await expect(panel).toContainText("whole words, case-insensitive, longest first, in a single pass");
  expect(getCount).toBe(1);

  // Edit profile and add a rule, then check matches with unsaved tuning.
  await panel.getByRole("radio", { name: "Dramatic" }).focus();
  await page.keyboard.press("Space");
  await panel.getByRole("button", { name: "Add rule" }).focus();
  await page.keyboard.press("Enter");
  await panel.getByRole("textbox", { name: "Word or phrase 2" }).fill("Gryphon");
  await panel.getByRole("textbox", { name: "Respelling 2" }).fill("Grif-un");

  await panel.getByRole("button", { name: "Check matches" }).focus();
  await page.keyboard.press("Enter");
  await expect(panel).toContainText("2 in selection, 3 outside (chapters 2, 5)");
  await expect(panel).toContainText("1 in selection, 0 outside");
  expect(matchBodies).toEqual([
    {
      profile: "dramatic",
      rules: [
        { match: "Cheshire", say: "Chesh-er" },
        { match: "Gryphon", say: "Grif-un" },
      ],
      chapters: "1",
    },
  ]);

  // Preview unsaved tuning; plays WAV via playBlob and allows Stop.
  await panel.getByRole("button", { name: "Preview excerpt" }).focus();
  await page.keyboard.press("Enter");
  await expect(panel.getByRole("button", { name: "Stop preview" })).toBeVisible();
  await panel.getByRole("button", { name: "Stop preview" }).focus();
  await page.keyboard.press("Enter");
  await expect(panel.getByRole("button", { name: "Preview excerpt" })).toBeVisible();
  expect(previewBodies).toEqual([
    {
      profile: "dramatic",
      rules: [
        { match: "Cheshire", say: "Chesh-er" },
        { match: "Gryphon", say: "Grif-un" },
      ],
      chapters: "1",
      sid: 1,
      count: 4,
    },
  ]);

  // Undo unsaved changes reverts locally without a PUT.
  await panel.getByRole("button", { name: "Undo" }).focus();
  await page.keyboard.press("Enter");
  await expect(panel.getByRole("radio", { name: "Default" })).toBeChecked();
  await expect(panel.getByRole("textbox", { name: "Word or phrase 2" })).toBeHidden();
  expect(putBodies).toHaveLength(0);

  // Edit again (Natural + remove first rule), Save -> PUT with rev-1 and invalidates plan.
  await panel.getByRole("radio", { name: "Natural" }).check();
  await panel.getByRole("button", { name: "Remove rule 1" }).click();
  await panel.getByRole("button", { name: "Save narration" }).focus();
  await page.keyboard.press("Enter");
  await expect(panel.getByRole("status")).toContainText("Narration settings saved");
  await expect(render.getByLabel("Plan")).toBeHidden();
  expect(putBodies).toEqual([{ profile: "natural", rules: [], revision: "rev-1" }]);

  // Queue again, then UI Undo restores previous saved version using current revision (rev-2) and invalidates plan.
  await render.getByRole("button", { name: "Make audio" }).click();
  await expect(render.getByText(/Audio queued/)).toBeVisible();
  await expect(render.getByLabel("Plan")).toBeVisible();
  await panel.getByRole("button", { name: "Undo" }).focus();
  await page.keyboard.press("Enter");
  await expect(panel.getByRole("status")).toContainText("Restored last saved narration settings");
  await expect(panel.getByRole("radio", { name: "Default" })).toBeChecked();
  await expect(panel.getByRole("textbox", { name: "Word or phrase 1" })).toHaveValue("Cheshire");
  await expect(render.getByLabel("Plan")).toBeHidden();
  expect(putBodies).toEqual([
    { profile: "natural", rules: [], revision: "rev-1" },
    { profile: "default", rules: [{ match: "Cheshire", say: "Chesh-er" }], revision: "rev-2" },
  ]);
});
