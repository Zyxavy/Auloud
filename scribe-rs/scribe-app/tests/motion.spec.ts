import { readFileSync } from "node:fs";
import { expect, test, type Request } from "@playwright/test";
import { installApi, silentMp3, silentWav } from "./helpers.ts";

const API = "http://127.0.0.1:8137";
const cors = (req: Request) => ({
  "Access-Control-Allow-Origin": req.headers()["origin"] ?? "*",
  "Access-Control-Allow-Headers": "X-Auloud-Token, Content-Type, Last-Event-ID",
  "Access-Control-Allow-Methods": "GET, POST, PUT, PATCH, DELETE",
  Vary: "Origin",
});

const fixture = (name: string) =>
  JSON.parse(readFileSync(new URL(`./fixtures/${name}`, import.meta.url), "utf8"));

const bookOverrides = {
  "GET /api/books": "books-list.json",
  "GET /api/books/book-alice": "book-detail.json",
  "GET /api/books/book-alice/cast": "cast.json",
  "GET /api/books/book-alice/quotes": "quotes.json",
  "GET /api/cast/voices": "voices-kokoro.json",
};

// Player title hash parity for the three books-list fixtures.
const coverTones = ["primary", "secondary", "secondary"];

test("normal motion uses 150ms/250ms Material easing, keeps focus immediate and lamp static, and reduced motion cuts instantly", async ({ page }) => {
  const cast = { ...fixture("cast.json"), impact_preview: true };
  await installApi(page, {
    ...bookOverrides,
    "GET /api/books/book-alice/cast": { body: cast },
    "PATCH /api/books/book-alice/cast": "patch-result.json",
  });
  await page.route(`${API}/api/books/book-alice/cast?preview=true`, async (route) => {
    const headers = cors(route.request());
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers });
    await route.fulfill({
      status: 200,
      headers,
      contentType: "application/json",
      body: JSON.stringify({ chapters: [1], sentences: 4, requests: 2, estimated_seconds: 3 }),
    });
  });
  await page.route(`${API}/api/voices/am_onyx.wav`, (route) =>
    route.fulfill({ status: 200, headers: cors(route.request()), contentType: "audio/wav", body: silentWav() }),
  );

  await page.emulateMedia({ colorScheme: "light", reducedMotion: "no-preference" });
  await page.goto("/");

  // Interactive transitions use 150ms Material standard easing and keep keyboard focus immediate.
  const addBook = page.getByRole("button", { name: "Add book" });
  await expect(addBook).toBeVisible();
  await expect(addBook).toHaveCSS("transition-duration", "0.15s");
  await expect(addBook).toHaveCSS("transition-timing-function", "cubic-bezier(0.2, 0, 0, 1)");
  const addProps = await addBook.evaluate((el) => getComputedStyle(el).transitionProperty);
  expect(addProps).not.toContain("outline");

  const firstBookRow = page.getByRole("list", { name: "Books" }).getByRole("listitem").first();
  await expect(firstBookRow).toHaveCSS("transition-duration", "0.15s");
  await expect(firstBookRow).toHaveCSS("transition-timing-function", "cubic-bezier(0.2, 0, 0, 1)");

  // Select book and switch to Make audio to check 250ms fade-through and 150ms disclosure.
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).click();
  await page.getByRole("navigation", { name: "Screens" }).getByRole("button", { name: "Make audio" }).click();
  const renderPanel = page.locator(".books-shell > .view-panel:not([hidden])").filter({ has: page.getByRole("heading", { name: "Make audio", exact: true }) });
  await expect(renderPanel).toHaveCSS("animation-duration", "0.25s");
  await expect(renderPanel).toHaveCSS("animation-timing-function", "cubic-bezier(0.2, 0, 0, 1)");
  await expect(renderPanel).toHaveCSS("animation-iteration-count", "1");

  const customize = page.getByRole("region", { name: "Make audio" }).locator("details");
  await customize.locator("summary").click();
  const disclosed = customize.locator(":scope > :not(summary)").first();
  await expect(disclosed).toHaveCSS("animation-duration", "0.15s");

  // Switch to Cast to verify static On Air lamp and 150ms dialog without blur or heavy shadow.
  await page.getByRole("navigation", { name: "Screens" }).getByRole("button", { name: "Cast", exact: true }).click();
  const castRegion = page.getByRole("region", { name: "Cast", exact: true });
  await castRegion.getByRole("button", { name: /Play sample for narrator/i }).click();
  const onAir = castRegion.locator(".on-air");
  await expect(onAir).toBeVisible();
  const lampAnim = await onAir.evaluate((el) => ({
    self: getComputedStyle(el).animationName,
    dot: getComputedStyle(el, "::before").animationName,
  }));
  expect(lampAnim).toEqual({ self: "none", dot: "none" });
  await castRegion.getByRole("button", { name: "Stop" }).click();

  await castRegion.getByLabel("Voice for narrator").selectOption("am_adam");
  const dialog = page.getByRole("dialog");
  await expect(dialog).toBeVisible();
  await expect(dialog).toHaveCSS("animation-duration", "0.15s");
  await expect(dialog).toHaveCSS("backdrop-filter", "none");
  await expect(dialog).toHaveCSS("box-shadow", "none");

  // Switch to reduced motion: every transition and animation becomes an instant cut.
  await page.emulateMedia({ colorScheme: "light", reducedMotion: "reduce" });
  await expect(dialog).toHaveCSS("animation-duration", "0s");
  await expect(dialog).toHaveCSS("animation-name", "none");
  await dialog.getByRole("button", { name: "Cancel" }).click();

  await page.getByRole("navigation", { name: "Screens" }).getByRole("button", { name: "Make audio" }).click();
  await expect(disclosed).toHaveCSS("animation-duration", "0s");
  await expect(disclosed).toHaveCSS("animation-name", "none");

  await page.getByRole("navigation", { name: "Screens" }).getByRole("button", { name: "Books", exact: true }).click();
  await expect(addBook).toHaveCSS("transition-duration", "0s");
  await expect(firstBookRow).toHaveCSS("transition-duration", "0s");
  const booksPanel = page.locator("section.books.view-panel");
  await expect(booksPanel).toHaveCSS("animation-duration", "0s");
  await expect(booksPanel).toHaveCSS("animation-name", "none");
});

test("generated covers and vendored SVG symbols render deterministically across themes and audio controls", async ({ page }) => {
  const buildJob = { ...fixture("build-job.json"), id: "job-cover-1", book_id: "book-alice", state: "running" };
  await installApi(page, {
    ...bookOverrides,
    "GET /api/jobs": { body: { jobs: [buildJob] } },
  });
  await page.route(`${API}/api/jobs/job-cover-1/chapters`, async (route) => {
    const headers = cors(route.request());
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers });
    await route.fulfill({
      status: 200,
      headers,
      contentType: "application/json",
      body: JSON.stringify({ chapters: [{ chapter: 1, state: "ready" }] }),
    });
  });
  await page.route(`${API}/api/jobs/job-cover-1/chapters/1/listen`, async (route) => {
    const headers = cors(route.request());
    if (route.request().method() === "OPTIONS") return route.fulfill({ status: 204, headers });
    await route.fulfill({ status: 200, headers, contentType: "audio/mpeg", body: silentMp3(40) });
  });

  await page.emulateMedia({ colorScheme: "light", reducedMotion: "no-preference" });
  await page.goto("/");

  // Left rail and drop zone icons are inline SVGs marked aria-hidden so labels stay clean.
  const nav = page.getByRole("navigation", { name: "Screens" });
  await expect(nav).toBeVisible();
  const navButtons = nav.getByRole("button");
  const navCount = await navButtons.count();
  expect(navCount).toBeGreaterThanOrEqual(9);
  await expect(nav.locator("button svg[aria-hidden='true']")).toHaveCount(navCount);
  await expect(page.locator(".drop-hint svg[aria-hidden='true']")).toHaveCount(1);

  // Deterministic book covers in library list.
  const books = fixture("books-list.json").books as { title: string; author: string | null }[];
  const listCovers = page.locator("#book-list .cover");
  await expect(listCovers).toHaveCount(books.length);
  for (let i = 0; i < books.length; i++) {
    const cover = listCovers.nth(i);
    const tone = coverTones[i];
    await expect(cover).toHaveAttribute("aria-hidden", "true");
    await expect(cover).toHaveAttribute("data-cover-tone", tone);
    await expect(cover).toHaveCSS(
      "background-color",
      tone === "secondary" ? "rgb(243, 225, 182)" : "rgb(255, 218, 208)",
    );
    await expect(cover.locator(".title")).toHaveAttribute("data-text", books[i].title);
    await expect(cover.locator(".title")).toHaveCSS("font-family", /Source Serif 4/);
    if (books[i].author) {
      await expect(cover.locator(".author")).toHaveCSS("font-family", /Roboto Condensed/);
      await expect(cover.locator(".author")).toHaveCSS("text-transform", "uppercase");
    } else {
      await expect(cover.locator(".author")).toHaveCount(0);
    }
  }

  // Dark theme updates generated cover grounds to dark container tokens.
  await page.emulateMedia({ colorScheme: "dark", reducedMotion: "no-preference" });
  for (let i = 0; i < books.length; i++) {
    const tone = coverTones[i];
    await expect(listCovers.nth(i)).toHaveCSS(
      "background-color",
      tone === "secondary" ? "rgb(83, 69, 42)" : "rgb(116, 41, 26)",
    );
  }

  // Selecting Alice shows detail cover and stepper icons.
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).click();
  const detailCover = page.locator(".detail .cover");
  await expect(detailCover).toBeVisible();
  await expect(detailCover).toHaveAttribute("data-cover-tone", "secondary");
  await expect(page.getByRole("list", { name: "Book steps" }).locator("svg[aria-hidden='true']")).toHaveCount(6);

  // Audio controls carry inline SVG symbols in BuildChapters and Cast.
  await nav.getByRole("button", { name: "Make audio" }).click();
  const listenBtn = page.getByRole("button", { name: "Listen to chapter 1" });
  await expect(listenBtn.locator("svg[aria-hidden='true']")).toHaveCount(1);
  await listenBtn.click();
  const player = page.getByRole("region", { name: "Chapter audio player" });
  await expect(player.locator("button svg[aria-hidden='true']")).toHaveCount(2);

  await nav.getByRole("button", { name: "Cast", exact: true }).click();
  await expect(page.getByRole("button", { name: /Play sample for narrator/i }).locator("svg[aria-hidden='true']")).toHaveCount(1);
});

for (const scheme of ["light", "dark"] as const) {
  test(`${scheme} theme at 900x600 and 130% text scale has zero horizontal overflow and deterministic screenshots`, async ({ page }) => {
    await page.setViewportSize({ width: 900, height: 600 });
    await page.emulateMedia({ colorScheme: scheme, reducedMotion: "reduce" });

    async function checkScreenshot(state: string) {
      await page.evaluate(() => document.fonts.ready.then(() => true));
      const first = await page.screenshot({ path: `tests/screenshots/motion-${state}-900x600-130-${scheme}.png` });
      const second = await page.screenshot();
      expect(second.length).toBe(first.length);
      expect(second.every((byte, index) => byte === first[index])).toBe(true);
    }

    await installApi(page);
    await page.goto("/");
    await page.addStyleTag({ content: "html { font-size: 130%; }" });
    await expect(page.locator(".empty svg[aria-hidden='true']")).toHaveCount(1);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true);
    await checkScreenshot("empty");

    // Populated Books + workflow views check and screenshot.
    await page.unrouteAll({ behavior: "ignoreErrors" });
    await installApi(page, bookOverrides);
    await page.goto("/");
    await page.addStyleTag({ content: "html { font-size: 130%; }" });
    await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).click();
    await expect(page.getByRole("list", { name: "Book steps" })).toBeVisible();
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true);
    await checkScreenshot("books");

    const nav = page.getByRole("navigation", { name: "Screens" });
    for (const label of ["Cast", "Make audio", "Check audio", "Send to tablet"]) {
      await nav.getByRole("button", { name: label, exact: true }).click();
      await expect(page.getByRole("heading", { name: label, exact: true })).toBeVisible();
      expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true);
    }
  });
}

test("150-row cast table stays smooth at 900x600 under normal motion", async ({ page }) => {
  const big = fixture("cast.json");
  big.stats = Array.from({ length: 150 }, (_, i) => ({
    ...big.stats[0],
    character: i === 0 ? "narrator" : `Character ${i}`,
    kind: i === 0 ? "narrator" : "character",
  }));
  await page.setViewportSize({ width: 900, height: 600 });
  await page.emulateMedia({ colorScheme: "light", reducedMotion: "no-preference" });
  await installApi(page, {
    ...bookOverrides,
    "GET /api/books/book-alice/cast": { body: big },
  });

  await page.goto("/");
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).click();
  await page.getByRole("navigation", { name: "Screens" }).getByRole("button", { name: "Cast", exact: true }).click();

  const rows = page.getByRole("table", { name: "Cast" }).getByRole("row");
  await expect(rows).toHaveCount(151);

  const firstBodyRow = rows.nth(1);
  await expect(firstBodyRow).toHaveCSS("content-visibility", "auto");
  await expect(firstBodyRow).toHaveCSS("animation-name", "none");

  const lastRow = rows.last();
  await lastRow.scrollIntoViewIfNeeded();
  await expect(lastRow.getByRole("button", { name: /Play sample for Character 149/i })).toBeVisible();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true);
});
