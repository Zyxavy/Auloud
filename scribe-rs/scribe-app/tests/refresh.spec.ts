import { expect, test } from "@playwright/test";
import { installApi } from "./helpers.ts";

test("Books and Jobs share one timer and hidden Books skips detail reads", async ({ page }) => {
  await installApi(page, {
    "GET /api/books": "books-list.json",
    "GET /api/books/book-alice": "book-detail.json",
  });
  const now = new Date("2026-01-01T00:00:00Z");
  await page.clock.install({ time: now });
  await page.clock.pauseAt(new Date(now.getTime() + 1000));
  const counts = { "/api/books": 0, "/api/jobs": 0, "/api/books/book-alice": 0 };
  page.on("request", (request) => {
    const path = new URL(request.url()).pathname;
    if (request.method() === "GET" && Object.hasOwn(counts, path)) counts[path as keyof typeof counts]++;
  });
  await page.goto("/");
  await page.getByRole("button", { name: /^Alice/ }).click();
  await expect.poll(() => counts).toEqual({ "/api/books": 1, "/api/jobs": 1, "/api/books/book-alice": 1 });
  await page.clock.runFor(2000);
  await expect.poll(() => counts["/api/books/book-alice"]).toBe(2);
  await page.getByRole("button", { name: "Jobs", exact: true }).click();
  for (const total of [3, 4, 5]) {
    await page.clock.runFor(2000);
    await expect.poll(() => counts).toEqual({ "/api/books": total, "/api/jobs": total, "/api/books/book-alice": 2 });
  }
  await page.getByRole("button", { name: "Books", exact: true }).click();
  await page.clock.runFor(2000);
  await expect.poll(() => counts["/api/books/book-alice"]).toBe(3);
});
