import { expect, test, type Page } from "@playwright/test";
import { installApi, type Answer } from "./helpers.ts";

const overrides = {
  "GET /api/books": "books-list.json",
  "GET /api/books/book-alice": "book-detail.json",
  "GET /api/books/book-alice/cast": "cast.json",
  "GET /api/books/book-alice/quotes": "quotes.json",
  "GET /api/cast/voices": "voices-kokoro.json",
  "POST /api/books/book-alice/plan": "plan.json",
  "POST /api/books/book-alice/build": "build-queued.json",
};

async function open(page: Page, extra: Record<string, Answer> = {}) {
  await installApi(page, { ...overrides, ...extra });
  await page.goto("/");
  await page.getByRole("radio", { name: "Alice's Adventures in Wonderland" }).focus();
  await page.keyboard.press("Space");
  await expect(page.getByRole("region", { name: "Make audio" })).toBeVisible();
}

test("keyboard only: pick a chapter, check the plan, start the render", async ({ page }, testInfo) => {
  const bodies: Record<string, string> = {};
  page.on("request", (req) => {
    if (req.method() === "POST" && /\/(plan|build)$/.test(req.url())) bodies[req.url().split("/").pop()!] = req.postData() ?? "";
  });
  await open(page);
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByRole("button", { name: "Make audio" }).focus();
  await page.keyboard.press("Enter");
  await expect(render.getByRole("status")).toHaveText("check the plan first");
  await render.getByRole("checkbox", { name: /^1\. The Amber Lamp/ }).focus();
  await page.keyboard.press("Space");
  await render.getByRole("button", { name: "Check plan" }).focus();
  await page.keyboard.press("Enter");
  await expect(render.getByLabel("Plan")).toContainText("chapters cached: 0, to render: 1");
  await testInfo.attach("Checked plan", {
    body: await render.screenshot({ path: "tests/screenshots/render.png" }),
    contentType: "image/png",
  });
  await render.getByRole("button", { name: "Make audio" }).focus();
  await page.keyboard.press("Enter");
  await expect(render.getByRole("status")).toContainText("Audio queued (job-1277fdfd42e1)");
  await expect(render.getByLabel("Plan")).toBeHidden();
  await testInfo.attach("Audio queued", { body: await render.screenshot(), contentType: "image/png" });
  expect(JSON.parse(bodies.plan)).toEqual({ device: "auto", chapters: "1" });
  expect(JSON.parse(bodies.build)).toEqual({ device: "auto", chapters: "1" });
});

test("typing a range clears the boxes and the plan", async ({ page }) => {
  await open(page);
  const render = page.getByRole("region", { name: "Make audio" });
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

test("switching tabs keeps the book and render plan; a device change clears the plan", async ({ page }) => {
  await open(page);
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByRole("checkbox", { name: /^1\. The Amber Lamp/ }).check();
  await render.getByRole("button", { name: "Check plan" }).click();
  await expect(render.getByLabel("Plan")).toBeVisible();
  await page.getByRole("button", { name: "Jobs", exact: true }).click();
  await expect(render).toBeHidden();
  await page.getByRole("button", { name: "Books", exact: true }).click();
  await expect(render.getByRole("checkbox", { name: /^1\. The Amber Lamp/ })).toBeChecked();
  await expect(render.getByLabel("Plan")).toBeVisible();
  await render.getByRole("radio", { name: "cpu", exact: true }).check();
  await expect(render.getByLabel("Plan")).toBeHidden();
});

test("the Pages field shows only for a PDF", async ({ page }) => {
  await open(page);
  await expect(page.getByRole("textbox", { name: "Pages" })).toBeHidden();
});

test("a double click on Make audio posts one build", async ({ page }) => {
  let builds = 0;
  page.on("request", (req) => {
    if (req.method() === "POST" && req.url().endsWith("/build")) builds++;
  });
  await open(page);
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByRole("button", { name: "Check plan" }).click();
  await expect(render.getByLabel("Plan")).toBeVisible();
  await render.getByRole("button", { name: "Make audio" }).dblclick();
  await expect(render.getByRole("status")).toContainText("Audio queued");
  expect(builds).toBe(1);
});

test("a failed settings load shows an error instead of loading forever", async ({ page }) => {
  await open(page, { "GET /api/settings": { status: 500, body: { file: "settings", rule: "boom", message: "no settings" } } });
  const render = page.getByRole("region", { name: "Make audio" });
  await expect(render.getByRole("status")).toContainText("Could not load settings");
  await expect(render.getByText("keep-awake: loading")).toBeHidden();
});

test("a PDF book shows Pages and sends pages", async ({ page }) => {
  let body = "";
  page.on("request", (req) => {
    if (req.method() === "POST" && req.url().endsWith("/plan")) body = req.postData() ?? "";
  });
  await installApi(page, { ...overrides, "GET /api/books/book-moby": "book-detail.json", "POST /api/books/book-moby/plan": "plan.json" });
  await page.goto("/");
  await page.getByRole("radio", { name: /Moby/ }).focus();
  await page.keyboard.press("Space");
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByRole("textbox", { name: "Pages" }).fill("5-6");
  await render.getByRole("button", { name: "Check plan" }).click();
  await expect(render.getByLabel("Plan")).toBeVisible();
  expect(JSON.parse(body)).toEqual({ device: "auto", pages: "5-6" });
});
