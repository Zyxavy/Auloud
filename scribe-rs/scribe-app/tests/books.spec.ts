import { readFileSync } from "node:fs";
import { expect, test } from "@playwright/test";
import { installApi } from "./helpers.ts";

test("books list shows each book with its status chip", async ({ page }) => {
  await installApi(page, { "GET /api/books": "books-list.json" });
  await page.goto("/");
  const list = page.getByRole("list", { name: "Books" });
  await expect(list.getByRole("listitem")).toHaveCount(3);
  await expect(list.getByText("Alice's Adventures in Wonderland")).toBeVisible();
  await expect(list.getByText("Ready", { exact: true })).toBeVisible();
  await expect(list.getByText("1 audiobook")).toBeVisible();
  await expect(list.getByText("cast edited")).toBeVisible();
  await expect(list.getByText("Making audio 42%")).toBeVisible();
  await expect(list.getByText("Draft failed")).toBeVisible();
  await expect(page.getByRole("button", { name: "Add book" })).toBeEnabled();
  await page.screenshot({ path: "tests/screenshots/books.png" });
});

test("empty library says how to start", async ({ page }) => {
  await installApi(page);
  await page.goto("/");
  await expect(page.getByRole("heading", { name: "No books yet." })).toBeVisible();
  await expect(page.getByText("Use Add book to import an EPUB or PDF and start its draft.")).toBeVisible();
  await page.screenshot({ path: "tests/screenshots/books-empty.png" });
});

test("keyboard only: Tab to Add book, Enter uploads the picked file", async ({ page }) => {
  await installApi(page, {
    "GET /api/books": "books-list.json",
    "GET /api/books/book-alice": "book-detail.json",
    "POST /api/books/upload": { body: { book_id: "book-alice", filename: "book.epub", status: "drafting" } },
  });
  const uploads: { token: string | undefined; type: string | undefined; body: string }[] = [];
  page.on("request", (req) => {
    if (req.method() === "POST" && req.url().endsWith("/api/books/upload")) {
      uploads.push({ token: req.headers()["x-auloud-token"], type: req.headers()["content-type"], body: req.postData() ?? "" });
    }
  });
  await page.goto("/");
  await expect(page.getByRole("button", { name: "Add book" })).toBeVisible();
  await page.keyboard.press("Tab");
  await expect(page.getByRole("link", { name: "Skip to content" })).toBeFocused();
  const add = page.getByRole("button", { name: "Add book" });
  for (let i = 0; i < 30 && !(await add.evaluate((el) => el === document.activeElement)); i++) {
    await page.keyboard.press("Tab");
  }
  await expect(add).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(page.getByRole("status").filter({ hasText: "Added book.epub" })).toBeVisible();
  await expect(page.getByRole("heading", { name: "EPUB2 Minimal" }).first()).toBeVisible();
  expect(uploads).toHaveLength(1);
  expect(uploads[0].token).toBe("test-token");
  expect(uploads[0].type).toContain("multipart/form-data");
  expect(uploads[0].body).toContain('name="file"');
  expect(uploads[0].body).toContain('filename="mock-book.epub"');
});

test("retrying a library error restores focus to Add book", async ({ page }) => {
  let fail = true;
  await installApi(page);
  await page.route("http://127.0.0.1:8137/api/books", async (route) => {
    if (route.request().method() !== "GET") return route.fallback();
    const cors = { "Access-Control-Allow-Origin": route.request().headers()["origin"] ?? "*" };
    if (fail) return route.fulfill({ status: 500, headers: cors, contentType: "application/json", body: JSON.stringify({ detail: "boom" }) });
    return route.fulfill({ status: 200, headers: cors, contentType: "application/json", body: JSON.stringify({ books: [] }) });
  });
  await page.goto("/");
  await expect(page.getByRole("alert")).toContainText("Could not load books");
  fail = false;
  await page.getByRole("button", { name: "Retry loading books" }).click();
  await expect(page.getByRole("alert")).toHaveCount(0);
  await expect(page.getByText("No books yet.")).toBeVisible();
  await expect(page.getByRole("button", { name: "Add book" })).toBeFocused();
});

test("keyboard: arrow keys move the single selection between books", async ({ page }) => {
  await installApi(page, { "GET /api/books": "books-list.json" });
  await page.goto("/");
  const alice = page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true });
  const moby = page.getByRole("button", { name: /^Moby-Dick/ });
  await expect(alice).toHaveAttribute("aria-pressed", "false");
  await alice.focus();
  await page.keyboard.press("Space");
  await expect(alice).toHaveAttribute("aria-pressed", "true");
  await page.keyboard.press("ArrowDown");
  await expect(moby).toHaveAttribute("aria-pressed", "true");
  await expect(moby).toBeFocused();
  await expect(alice).toHaveAttribute("aria-pressed", "false");
  await expect(page.getByRole("listitem").filter({ has: moby })).toHaveClass(/selected/);
});

test("Cancel draft shows only for a cancellable draft and posts the cancel", async ({ page }) => {
  await installApi(page, {
    "GET /api/books": "books-list.json",
    "GET /api/jobs": "jobs-draft-running.json",
    "POST /api/jobs/job-draft-run1/cancel": "job-cancelled.json",
  });
  const calls: { method: string; path: string; token: string | undefined }[] = [];
  page.on("request", (req) => {
    if (req.method() !== "GET" && req.method() !== "OPTIONS") {
      calls.push({ method: req.method(), path: new URL(req.url()).pathname, token: req.headers()["x-auloud-token"] });
    }
  });
  await page.goto("/");
  await expect(page.getByRole("button", { name: /^Cancel draft/ })).toHaveCount(1);
  await page.getByRole("button", { name: /^Cancel draft/ }).click();
  await expect(page.getByRole("status").filter({ hasText: "Cancelled the draft" })).toBeVisible();
  await expect(page.getByRole("button", { name: /^Remove A Study in Scarlet/ })).toBeFocused();
  expect(calls).toEqual([{ method: "POST", path: "/api/jobs/job-draft-run1/cancel", token: "test-token" }]);
});

test("Remove asks first: Cancel keeps the book, Confirm deletes it", async ({ page }) => {
  await installApi(page, { "GET /api/books": "books-list.json", "DELETE /api/books/book-alice": "delete.json" });
  let removed = false;
  const deletes: { path: string; token: string | undefined }[] = [];
  await page.route("http://127.0.0.1:8137/api/books", async (route) => {
    if (route.request().method() !== "GET" || !removed) return route.fallback();
    const body = JSON.parse(readFileSync(new URL("./fixtures/books-list.json", import.meta.url), "utf8"));
    body.books = body.books.filter((b: { id: string }) => b.id !== "book-alice");
    const cors = { "Access-Control-Allow-Origin": route.request().headers()["origin"] ?? "*" };
    return route.fulfill({ status: 200, headers: cors, contentType: "application/json", body: JSON.stringify(body) });
  });
  page.on("request", (req) => {
    if (req.method() === "DELETE") {
      removed = true;
      deletes.push({ path: new URL(req.url()).pathname, token: req.headers()["x-auloud-token"] });
    }
  });
  await page.goto("/");
  const list = page.getByRole("list", { name: "Books" });
  const alice = list.getByRole("listitem").filter({ hasText: "Alice's Adventures" });

  await alice.getByRole("button", { name: /^Remove/ }).click();
  await expect(alice.getByRole("button", { name: /^Confirm remove/ })).toBeFocused();
  await expect(alice.getByRole("button", { name: /^Confirm remove/ })).toHaveAccessibleDescription(
    "This removes the imported book, its draft, and its audiobooks from this workspace.",
  );
  await page.screenshot({ path: "tests/screenshots/books-remove-confirm.png" });
  await alice.getByRole("button", { name: /^Cancel remove/ }).click();
  await expect(alice.getByRole("button", { name: /^Remove/ })).toBeFocused();
  await expect(alice.getByRole("button", { name: /^Confirm remove/ })).toHaveCount(0);
  expect(deletes).toEqual([]);

  await alice.getByRole("button", { name: /^Remove/ }).click();
  await alice.getByRole("button", { name: /^Confirm remove/ }).click();
  await expect(list.getByText("Alice's Adventures")).toHaveCount(0);
  await expect(list.getByRole("listitem")).toHaveCount(2);
  expect(deletes).toEqual([{ path: "/api/books/book-alice", token: "test-token" }]);
});

test("a failed remove shows the API error and keeps the row", async ({ page }) => {
  await installApi(page, {
    "GET /api/books": "books-list.json",
    "DELETE /api/books/book-alice": "error-404-book.json",
  });
  await page.goto("/");
  const alice = page.getByRole("listitem").filter({ hasText: "Alice's Adventures" });
  await alice.getByRole("button", { name: /^Remove/ }).click();
  await alice.getByRole("button", { name: /^Confirm remove/ }).click();
  await expect(page.getByRole("status").filter({ hasText: "Could not remove the book" })).toBeVisible();
  await expect(alice).toBeVisible();
});

test("a poll in flight during Remove cannot bring the removed row back", async ({ page }) => {
  await installApi(page, { "GET /api/books": "books-list.json", "DELETE /api/books/book-alice": "delete.json" });
  await page.clock.install();
  await page.clock.pauseAt(new Date(Date.now() + 1000));
  const full = JSON.parse(readFileSync(new URL("./fixtures/books-list.json", import.meta.url), "utf8"));
  let removed = false;
  let gets = 0;
  let release: () => void = () => {};
  const gate = new Promise<void>((resolve) => (release = resolve));
  let held: () => void = () => {};
  const heldSeen = new Promise<void>((resolve) => (held = resolve));
  let deletes = 0;
  page.on("request", (req) => {
    if (req.method() === "DELETE") {
      removed = true;
      deletes++;
    }
  });
  await page.route("http://127.0.0.1:8137/api/books", async (route) => {
    if (route.request().method() !== "GET") return route.fallback();
    const n = ++gets;
    // Hold the shared refresh that follows the initial library load.
    const stale = n === 2;
    if (stale) {
      held();
      await gate;
    }
    const books = !stale && removed ? full.books.filter((b: { id: string }) => b.id !== "book-alice") : full.books;
    const cors = { "Access-Control-Allow-Origin": route.request().headers()["origin"] ?? "*" };
    return route.fulfill({ status: 200, headers: cors, contentType: "application/json", body: JSON.stringify({ books }) });
  });
  await page.goto("/");
  const alice = page.getByRole("listitem").filter({ hasText: "Alice's Adventures" });
  await alice.getByRole("button", { name: /^Remove/ }).click();
  await expect.poll(() => gets).toBe(1);
  await page.clock.runFor(2100);
  await heldSeen;
  await alice.getByRole("button", { name: /^Confirm remove/ }).click();
  await expect.poll(() => deletes).toBe(1);
  await expect(alice).toHaveCount(0);
  release();
  await page.clock.runFor(200); // keep the next poll from masking a stale overwrite
  await expect(alice).toHaveCount(0);
  expect(deletes).toBe(1);
  await expect(page.getByRole("button", { name: "Add book" })).toBeFocused();
});

test("an older detail response cannot replace the latest retry for the same book", async ({ page }) => {
  await installApi(page, { "GET /api/books": "books-list.json" });
  await page.clock.install();
  await page.clock.pauseAt(new Date(Date.now() + 1000));
  const path = "http://127.0.0.1:8137/api/books/book-alice";
  const detail = JSON.parse(readFileSync(new URL("./fixtures/book-detail.json", import.meta.url), "utf8"));
  let requests = 0;
  let releaseOld!: () => void;
  const oldResponse = new Promise<void>((resolve) => { releaseOld = resolve; });
  await page.route(path, async (route) => {
    const number = ++requests;
    const headers = { "Access-Control-Allow-Origin": route.request().headers()["origin"] ?? "*" };
    if (number === 1) return route.fulfill({ status: 503, headers, json: { detail: "Try again" } });
    if (number === 2) await oldResponse;
    return route.fulfill({
      status: 200, headers,
      json: { ...detail, title: number === 2 ? "Older detail" : "Latest detail" },
    });
  });
  await page.goto("/");
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).click();
  const retry = page.getByRole("button", { name: "Retry loading book details" });
  await retry.click();
  await expect.poll(() => requests).toBe(2);
  await retry.click();
  const latest = page.getByRole("heading", { name: "Latest detail" });
  await expect(latest).toBeFocused();
  const addBook = page.getByRole("button", { name: "Add book" });
  await addBook.focus();
  const arrived = page.waitForResponse(path);
  releaseOld();
  await arrived;
  await page.clock.runFor(100);
  await expect(latest).toBeVisible();
  await expect(addBook).toBeFocused();
});

test("keyboard: selecting a book shows its detail stepper", async ({ page, colorScheme }) => {
  await installApi(page, {
    "GET /api/books": "books-list.json",
    "GET /api/books/book-alice": "book-detail.json",
    "GET /api/books/book-alice/cast": "cast.json",
    "GET /api/books/book-alice/quotes": "quotes.json",
    "GET /api/cast/voices": "voices-kokoro.json",
  });
  await page.goto("/");
  await expect(page.getByRole("list", { name: "Book steps" })).toHaveCount(0);
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).focus();
  await page.keyboard.press("Space");
  await expect(page.getByRole("heading", { name: "EPUB2 Minimal" })).toBeVisible();
  const steps = page.getByRole("list", { name: "Book steps" }).getByRole("listitem");
  await expect(steps).toHaveCount(6);
  await expect(steps.nth(1)).toContainText("Done");
  await expect(steps.nth(1)).toContainText("2 chapters");
  await expect(steps.nth(3)).toContainText("Pending");
  await expect(steps.nth(3)).toContainText("no audio yet");
  await page.getByRole("navigation").getByRole("button", { name: "Cast", exact: true }).click();
  await expect(page.getByRole("heading", { name: "Cast", exact: true })).toBeVisible();
  await page.screenshot({ path: `tests/screenshots/books-workspace-${colorScheme}.png` });
});
