import { expect, test } from "@playwright/test";
import { installApi } from "./helpers.ts";

test("books list shows each book with its status chip", async ({ page }) => {
  await installApi(page, { "GET /api/books": "books-list.json" });
  await page.goto("/");
  const list = page.getByRole("list", { name: "Books" });
  await expect(list.getByRole("listitem")).toHaveCount(3);
  await expect(list.getByText("Alice's Adventures in Wonderland")).toBeVisible();
  await expect(list.getByText("draft: done")).toBeVisible();
  await expect(list.getByText("1 bundles, valid")).toBeVisible();
  await expect(list.getByText("cast edited")).toBeVisible();
  await expect(list.getByText("rendering 42%")).toBeVisible();
  await expect(list.getByText("draft: failed")).toBeVisible();
  await expect(page.getByRole("button", { name: "Add book" })).toBeEnabled();
  await page.screenshot({ path: "tests/screenshots/books.png" });
});

test("empty library says how to start", async ({ page }) => {
  await installApi(page);
  await page.goto("/");
  await expect(page.getByText("No books yet. Add book to draft your first.")).toBeVisible();
  await page.screenshot({ path: "tests/screenshots/books-empty.png" });
});

test("keyboard only: Tab to Add book, Enter uploads the picked file", async ({ page }) => {
  await installApi(page, { "POST /api/books/upload": "upload.json" });
  const uploads: { token: string | undefined; type: string | undefined; body: string }[] = [];
  page.on("request", (req) => {
    if (req.method() === "POST" && req.url().endsWith("/api/books/upload")) {
      uploads.push({ token: req.headers()["x-auloud-token"], type: req.headers()["content-type"], body: req.postData() ?? "" });
    }
  });
  await page.goto("/");
  await expect(page.getByRole("button", { name: "Add book" })).toBeVisible();
  await page.keyboard.press("Tab"); // Restart helper
  await page.keyboard.press("Tab"); // Add book
  await expect(page.getByRole("button", { name: "Add book" })).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(page.getByRole("status").filter({ hasText: "Added book.epub" })).toBeVisible();
  expect(uploads).toHaveLength(1);
  expect(uploads[0].token).toBe("test-token");
  expect(uploads[0].type).toContain("multipart/form-data");
  expect(uploads[0].body).toContain('name="file"');
  expect(uploads[0].body).toContain('filename="mock-book.epub"');
});

test("a load error clears on the next successful refresh", async ({ page }) => {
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
  await expect(page.getByRole("alert")).toHaveCount(0, { timeout: 8000 });
  await expect(page.getByText("No books yet.")).toBeVisible();
});
