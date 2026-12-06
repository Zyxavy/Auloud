import { readFileSync } from "node:fs";
import { expect, test } from "@playwright/test";
import { installApi, type Answer } from "./helpers.ts";

const fixture = (name: string) => JSON.parse(readFileSync(new URL(`./fixtures/${name}`, import.meta.url), "utf8"));
const bundle = fixture("validate.json").bundles[0];
const withBundle = { ...fixture("book-detail.json"), bundles: [bundle] };

const overrides: Record<string, Answer> = {
  "GET /api/books": "books-list.json",
  "GET /api/books/book-alice": { body: withBundle },
  "GET /api/books/book-alice/cast": "cast.json",
  "GET /api/books/book-alice/quotes": "quotes.json",
  "GET /api/cast/voices": "voices-kokoro.json",
  "POST /api/books/book-alice/validate": "validate.json",
};

async function open(page: import("@playwright/test").Page, extra: Record<string, Answer> = {}) {
  await installApi(page, { ...overrides, ...extra });
  await page.goto("/");
  await page.getByRole("radio", { name: "Alice's Adventures in Wonderland" }).focus();
  await page.keyboard.press("Space");
  await expect(page.getByRole("region", { name: "Validate" })).toBeVisible();
}

test("keyboard only: Validate shows a tick, then Re-validate", async ({ page }) => {
  await open(page);
  const section = page.getByRole("region", { name: "Validate" });
  await section.getByRole("button", { name: "Validate" }).focus();
  await page.keyboard.press("Enter");
  await expect(section.getByRole("list", { name: "Validation results" })).toContainText(`${bundle.id}: valid`);
  await expect(section).toContainText("book validates");
  await page.screenshot({ path: "tests/screenshots/validate.png" });
  await expect(section.getByRole("button", { name: "Re-validate" })).toBeVisible();
});

test("findings are listed per file and rule", async ({ page }) => {
  const bad = { ...fixture("validate.json"), valid: false, validation: [{ file: "manifest.json", rule: "bad-shape", message: "no id" }], bundles: [{ ...bundle, valid: false, errors: [{ file: "audio/ch001.mp3", rule: "missing-audio", message: "gone" }] }] };
  await open(page, { "POST /api/books/book-alice/validate": { body: bad } });
  const section = page.getByRole("region", { name: "Validate" });
  await section.getByRole("button", { name: "Validate" }).click();
  await expect(section).toContainText("audio/ch001.mp3: missing-audio: gone");
  await expect(section).toContainText("manifest.json: bad-shape: no id");
});

test("no bundles names the next action", async ({ page }) => {
  await open(page, { "GET /api/books/book-alice": "book-detail.json" });
  await expect(page.getByRole("region", { name: "Validate" })).toContainText("Render a bundle first");
  await expect(page.getByRole("region", { name: "Validate" }).getByRole("button")).toHaveCount(0);
});
