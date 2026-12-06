import { expect, test } from "@playwright/test";
import { installApi } from "./helpers.ts";

test("system theme updates the palette and keeps both fonts local", async ({ page }) => {
  await installApi(page);
  await page.emulateMedia({ colorScheme: "light", reducedMotion: "reduce" });
  await page.goto("/");
  const addBook = page.getByRole("button", { name: "Add book" });
  await expect(addBook).toHaveCSS("background-color", "rgb(142, 47, 28)");
  await expect(addBook).toHaveCSS("color", "rgb(255, 255, 255)");
  await expect(addBook).toHaveCSS("transition-duration", "0s");
  await expect(page.locator("body")).toHaveCSS("background-color", "rgb(247, 242, 234)");
  const fonts = await page.evaluate(async () => [
    (await document.fonts.load('600 32px "Source Serif 4"'))[0]?.status,
    (await document.fonts.load('700 13px "Roboto Condensed"'))[0]?.status,
  ]);
  expect(fonts).toEqual(["loaded", "loaded"]);
  await page.emulateMedia({ colorScheme: "dark", reducedMotion: "reduce" });
  await expect(addBook).toHaveCSS("background-color", "rgb(255, 180, 162)");
  await expect(addBook).toHaveCSS("color", "rgb(92, 26, 11)");
  await expect(page.locator("body")).toHaveCSS("background-color", "rgb(22, 17, 14)");
});

test("workflow rail opens and focuses the right section at 130% text size", async ({ page }) => {
  await page.setViewportSize({ width: 900, height: 600 });
  await installApi(page, {
    "GET /api/books": "books-list.json",
    "GET /api/books/book-alice": "book-detail.json",
    "GET /api/books/book-alice/cast": "cast.json",
    "GET /api/books/book-alice/quotes": "quotes.json",
    "GET /api/cast/voices": "voices-kokoro.json",
  });
  await page.goto("/");
  await page.addStyleTag({ content: "html { font-size: 130%; }" });
  const book = page.getByRole("radio", { name: "Alice's Adventures in Wonderland" });
  await expect(book).toBeVisible();
  const workflow = page.getByRole("navigation", { name: "Screens" });
  await workflow.getByRole("link", { name: "Make audio" }).focus();
  await page.keyboard.press("Enter");
  await expect(book).toBeFocused();
  await page.keyboard.press("Space");
  const heading = page.getByRole("heading", { name: "Make audio", exact: true });
  await expect(heading).toBeVisible();
  await page.getByRole("button", { name: "Jobs", exact: true }).click();
  await workflow.getByRole("link", { name: "Make audio" }).focus();
  await page.keyboard.press("Enter");
  await expect(heading).toBeFocused();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true);
});
