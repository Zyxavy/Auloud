import { readFileSync } from "node:fs";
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
  const book = page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true });
  await expect(book).toBeVisible();
  const workflow = page.getByRole("navigation", { name: "Screens" });
  await workflow.getByRole("button", { name: "Make audio" }).focus();
  await page.keyboard.press("Enter");
  await expect(book).toBeFocused();
  await page.keyboard.press("Space");
  const heading = page.getByRole("heading", { name: "Make audio", exact: true });
  await expect(heading).toBeFocused();
  await page.getByRole("button", { name: "Jobs", exact: true }).click();
  await workflow.getByRole("button", { name: "Make audio" }).focus();
  await page.keyboard.press("Enter");
  await expect(heading).toBeFocused();
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true);
});

test("the book workspace fits beside the library, then stacks with keyboard access", async ({ page }) => {
  const fixtures = (name: string) => JSON.parse(readFileSync(new URL(`./fixtures/${name}.json`, import.meta.url), "utf8"));
  const list = fixtures("books-list");
  const detail = fixtures("book-detail");
  const title = "Alice's Adventures in Wonderland: " + "An expanded edition for the library. ".repeat(4).trim();
  list.books[0].title = detail.title = title;
  await page.setViewportSize({ width: 1280, height: 720 });
  await installApi(page, {
    "GET /api/books": { body: list },
    "GET /api/books/book-alice": { body: detail },
    "GET /api/books/book-alice/cast": "cast.json",
    "GET /api/books/book-alice/quotes": "quotes.json",
    "GET /api/cast/voices": "voices-kokoro.json",
  });
  await page.goto("/");
  await page.keyboard.press("Tab");
  await expect(page.getByRole("link", { name: "Skip to content" })).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(page.getByRole("main")).toBeFocused();

  const book = page.getByRole("button", { name: title, exact: true });
  await book.click();
  const library = page.getByRole("list", { name: "Books", exact: true });
  const heading = page.getByRole("heading", { name: title, exact: true });
  await expect(heading).toBeVisible();
  const wideList = (await library.boundingBox())!;
  const wideDetail = (await heading.boundingBox())!;
  expect(wideDetail.x).toBeGreaterThanOrEqual(wideList.x + wideList.width);
  expect(wideDetail.y).toBeCloseTo(wideList.y, 0);

  await page.setViewportSize({ width: 320, height: 640 });
  await expect(heading).toBeVisible();
  const narrowList = (await library.boundingBox())!;
  const narrowDetail = (await heading.boundingBox())!;
  expect(narrowDetail.y).toBeGreaterThanOrEqual(narrowList.y + narrowList.height);
  await page.getByRole("button", { name: "Go to book details" }).focus();
  await page.keyboard.press("Enter");
  await expect(heading).toBeFocused();
  await page.getByRole("navigation").getByRole("button", { name: "Cast", exact: true }).click();
  const cast = page.getByRole("region", { name: "Cast", exact: true });
  const voice = cast.getByRole("combobox", { name: "Voice for narrator" });
  const sample = cast.getByRole("button", { name: /Play sample for narrator/i });
  await expect(voice).toBeVisible();
  await expect(sample).toHaveCSS("white-space", "nowrap");
  expect((await sample.boundingBox())!.y).toBeGreaterThan((await voice.boundingBox())!.y);
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(320);
  await page.getByRole("navigation").getByRole("button", { name: "Send to tablet", exact: true }).click();
  await expect(page.getByRole("heading", { name: "Send to tablet", exact: true })).toBeVisible();
});
