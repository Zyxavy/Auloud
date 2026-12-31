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
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).focus();
  await page.keyboard.press("Space");
  await page.getByRole("navigation").getByRole("button", { name: "Check audio", exact: true }).click();
  await expect(page.getByRole("region", { name: "Check audio" })).toBeVisible();
}

test("unverified audio waits for Check audio before enabling transfer", async ({ page }) => {
  let checks = 0;
  page.on("request", (request) => {
    if (request.method() === "POST" && request.url().endsWith("/validate")) checks++;
  });
  await open(page, {
    "GET /api/books/book-alice": { body: {
      ...withBundle, id: "book-alice", valid: false, validation_status: "needs_revalidation",
      bundles: [{ ...bundle, valid: false, validation_status: "needs_revalidation" }],
    } },
  });
  const section = page.getByRole("region", { name: "Check audio" });
  await expect(section).toContainText("unverified");
  const send = page.getByRole("button", { name: "Send over Wi-Fi" });
  await page.getByRole("navigation").getByRole("button", { name: "Send to tablet", exact: true }).click();
  await expect(send).toHaveCount(0);
  await page.getByRole("navigation").getByRole("button", { name: "Check audio", exact: true }).click();

  expect(checks).toBe(0);
  await page.route("**/api/books/book-alice", (route) => route.fulfill({
    headers: { "Access-Control-Allow-Origin": "*", "Access-Control-Allow-Headers": "X-Auloud-Token" },
    json: { ...withBundle, id: "book-alice", valid: true, validation_status: "verified" },
  }));
  await section.getByRole("button", { name: "Check audio" }).click();
  await page.getByRole("navigation").getByRole("button", { name: "Send to tablet", exact: true }).click();
  await expect(send).toBeVisible();
  expect(checks).toBe(1);
});

test("keyboard only: Validate shows a tick, then Re-validate", async ({ page }) => {
  await open(page);
  const section = page.getByRole("region", { name: "Check audio" });
  await section.getByRole("button", { name: "Check audio" }).focus();
  await page.keyboard.press("Enter");
  await expect(section.getByRole("list", { name: "Validation results" })).toContainText(`${bundle.id}: valid`);
  await expect(section).toContainText("book validates");
  await section.screenshot({ path: "tests/screenshots/validate.png" });
  await expect(section.getByRole("button", { name: "Check again" })).toBeVisible();
});

test("findings are listed per file and rule", async ({ page }) => {
  const bad = { ...fixture("validate.json"), valid: false, validation: [{ file: "manifest.json", rule: "bad-shape", message: "no id" }], bundles: [{ ...bundle, valid: false, errors: [{ file: "audio/ch001.mp3", rule: "missing-audio", message: "gone" }] }] };
  await open(page, { "POST /api/books/book-alice/validate": { body: bad } });
  const section = page.getByRole("region", { name: "Check audio" });
  await section.getByRole("button", { name: "Check audio" }).click();
  await expect(section).toContainText("audio/ch001.mp3: missing-audio: gone");
  await expect(section).toContainText("manifest.json: bad-shape: no id");
});

test("no bundles names the next action", async ({ page }) => {
  await open(page, { "GET /api/books/book-alice": "book-detail.json" });
  await expect(page.getByRole("region", { name: "Check audio" })).toContainText("Make an audiobook before checking the audio");
  await expect(page.getByRole("region", { name: "Check audio" }).getByRole("button")).toHaveCount(0);
});

test("queueing another render clears validation from the earlier bundle", async ({ page }) => {
  await open(page, {
    "POST /api/books/book-alice/plan": "plan.json",
    "POST /api/books/book-alice/build": "build-queued.json",
  });
  const section = page.getByRole("region", { name: "Check audio" });
  await section.getByRole("button", { name: "Check audio" }).click();
  await expect(section.getByRole("list", { name: "Validation results" })).toBeVisible();
  await page.getByRole("navigation").getByRole("button", { name: "Make audio", exact: true }).click();
  const render = page.getByRole("region", { name: "Make audio" });
  const queued = page.waitForResponse("**/build");
  await render.getByRole("button", { name: "Make audio" }).click();
  await queued;
  await page.getByRole("navigation").getByRole("button", { name: "Check audio", exact: true }).click();
  await expect(section.getByRole("list", { name: "Validation results" })).toHaveCount(0);
  await expect(section.getByRole("button", { name: "Check audio", exact: true })).toBeVisible();
});
