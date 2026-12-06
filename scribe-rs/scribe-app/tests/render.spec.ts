import { expect, test, type Page } from "@playwright/test";
import { installApi } from "./helpers.ts";

const overrides = {
  "GET /api/books": "books-list.json",
  "GET /api/books/book-alice": "book-detail.json",
  "GET /api/books/book-alice/cast": "cast.json",
  "GET /api/books/book-alice/quotes": "quotes.json",
  "GET /api/cast/voices": "voices-kokoro.json",
  "POST /api/books/book-alice/plan": "plan.json",
  "POST /api/books/book-alice/build": "build-queued.json",
};

async function open(page: Page, extra: Record<string, never | string> = {}) {
  await installApi(page, { ...overrides, ...extra });
  await page.goto("/");
  await page.getByRole("radio", { name: "Alice's Adventures in Wonderland" }).focus();
  await page.keyboard.press("Space");
  await expect(page.getByRole("region", { name: "Render" })).toBeVisible();
}

test("keyboard only: pick a chapter, check the plan, start the render", async ({ page }) => {
  const bodies: Record<string, string> = {};
  page.on("request", (req) => {
    if (req.method() === "POST" && /\/(plan|build)$/.test(req.url())) bodies[req.url().split("/").pop()!] = req.postData() ?? "";
  });
  await open(page);
  const render = page.getByRole("region", { name: "Render" });
  await render.getByRole("button", { name: "Start render" }).focus();
  await page.keyboard.press("Enter");
  await expect(render.getByRole("status")).toHaveText("check the plan first");
  await render.getByRole("checkbox", { name: /^1\. The Amber Lamp/ }).focus();
  await page.keyboard.press("Space");
  await render.getByRole("button", { name: "Check plan" }).focus();
  await page.keyboard.press("Enter");
  await expect(render.getByLabel("Plan")).toContainText("chapters cached: 0, to render: 1");
  await page.screenshot({ path: "tests/screenshots/render.png" });
  await render.getByRole("button", { name: "Start render" }).focus();
  await page.keyboard.press("Enter");
  await expect(render.getByRole("status")).toContainText("render queued (job-1277fdfd42e1)");
  await expect(render.getByLabel("Plan")).toBeHidden();
  expect(JSON.parse(bodies.plan)).toEqual({ device: "auto", chapters: "1" });
  expect(JSON.parse(bodies.build)).toEqual({ device: "auto", chapters: "1" });
});

test("typing a range clears the boxes and the plan", async ({ page }) => {
  await open(page);
  const render = page.getByRole("region", { name: "Render" });
  const box = render.getByRole("checkbox", { name: /^1\. The Amber Lamp/ });
  await box.check();
  await render.getByRole("button", { name: "Check plan" }).click();
  await expect(render.getByLabel("Plan")).toBeVisible();
  await render.getByRole("textbox", { name: "Chapters (range)" }).fill("2");
  await expect(box).not.toBeChecked();
  await expect(render.getByLabel("Plan")).toBeHidden();
  await box.check();
  await expect(render.getByRole("textbox", { name: "Chapters (range)" })).toHaveValue("");
});

test("the Pages field shows only for a PDF", async ({ page }) => {
  await open(page);
  await expect(page.getByRole("textbox", { name: "Pages" })).toBeHidden();
});
