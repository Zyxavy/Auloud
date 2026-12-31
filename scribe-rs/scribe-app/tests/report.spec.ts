import { expect, test } from "@playwright/test";
import { installApi } from "./helpers.ts";

const overrides = {
  "GET /api/books": "books-list.json",
  "GET /api/books/book-alice": "book-detail.json",
  "GET /api/books/book-alice/cast": "cast.json",
  "GET /api/books/book-alice/quotes": "quotes.json",
  "GET /api/cast/voices": "voices-kokoro.json",
  "GET /api/books/book-alice/cast/report": "cast-report.json",
};

test("keyboard only: Load report, then Hide and Show it", async ({ page }) => {
  await installApi(page, overrides);
  await page.goto("/");
  await page.getByRole("button", { name: "Cast", exact: true }).press("Enter");
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).press("Enter");
  await page.getByText("Report", { exact: true }).press("Enter");
  const load = page.getByRole("button", { name: "Load report" });
  await load.focus();
  await page.keyboard.press("Enter");
  await expect(page.getByLabel("Report text")).toContainText("Low confidence: 1");
  await page.getByRole("region", { name: "Report" }).screenshot({ path: "tests/screenshots/report.png" });
  await page.keyboard.press("Enter"); // focus stays on the toggle
  await expect(page.getByLabel("Report text")).toBeHidden();
  await expect(page.getByRole("button", { name: "Show report" })).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(page.getByLabel("Report text")).toBeVisible();
});

test("a missing report shows the error and keeps Load report", async ({ page }) => {
  await installApi(page, { ...overrides, "GET /api/books/book-alice/cast/report": { status: 404, body: { file: "cast_report.md", rule: "report-not-found", message: "no report" } } });
  await page.goto("/");
  await page.getByRole("button", { name: "Cast", exact: true }).press("Enter");
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).press("Enter");
  await page.getByText("Report", { exact: true }).press("Enter");
  await page.getByRole("button", { name: "Load report" }).click();
  await expect(page.getByRole("region", { name: "Report" }).getByRole("status")).toBeVisible();
  await expect(page.getByRole("button", { name: "Load report" })).toBeVisible();
});

test("a saved cast change clears the old report", async ({ page }) => {
  await installApi(page, { ...overrides, "PATCH /api/books/book-alice/cast": "patch-result.json" });
  await page.goto("/");
  await page.getByRole("button", { name: "Cast", exact: true }).press("Enter");
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).press("Enter");
  await page.getByText("Report", { exact: true }).press("Enter");
  await page.getByRole("button", { name: "Load report" }).click();
  await expect(page.getByLabel("Report text")).toBeVisible();
  await page.getByLabel("Voice for narrator").selectOption("am_adam");
  await expect(page.getByLabel("Report text")).toHaveCount(0);
  await page.getByText("Report", { exact: true }).press("Enter");
  const fresh = page.waitForRequest((request) => request.url().endsWith("/cast/report"));
  await page.getByRole("button", { name: "Load report" }).click();
  await fresh;
  await expect(page.getByLabel("Report text")).toBeVisible();
});
