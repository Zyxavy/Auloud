import { expect, test } from "@playwright/test";
import { installApi } from "./helpers.ts";

test("desktop device feeds Render and keep-awake uses only the helper", async ({ page }) => {
  await installApi(page, {
    "GET /api/books": "books-list.json",
    "GET /api/books/book-alice": "book-detail.json",
    "PUT /api/settings": { body: { keep_awake: false, device: "auto" } },
    "POST /api/books/book-alice/plan": "plan.json",
    "POST /api/books/book-alice/build": "build-queued.json",
  });
  await page.goto("/");
  await page.getByRole("button", { name: "Voices", exact: true }).focus();
  await page.keyboard.press("Tab");
  await expect(page.getByRole("button", { name: "Settings", exact: true })).toBeFocused();
  await page.keyboard.press("Enter");
  const settings = page.getByRole("region", { name: "Settings" });
  await settings.getByLabel("Workspace").fill("D:\\Audiobooks");
  await settings.getByLabel("Helper path").fill("D:\\Scribe\\helper.exe");
  await settings.getByLabel("Default device").selectOption("cpu");
  await settings.getByRole("button", { name: "Save desktop settings" }).click();
  await expect(settings).toContainText("Reopen Scribe");
  const wake = page.waitForRequest((req) => req.method() === "PUT" && req.url().endsWith("/api/settings"));
  await settings.getByRole("checkbox", { name: "Keep awake while making audio" }).uncheck();
  const wakeRequest = await wake;
  expect(wakeRequest.postDataJSON()).toEqual({ keep_awake: false });
  expect(wakeRequest.headers()["x-auloud-token"]).toBe("test-token");
  await settings.screenshot({ path: "tests/screenshots/settings.png" });

  await page.getByRole("button", { name: "Books", exact: true }).click();
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).click();
  await page.getByRole("navigation").getByRole("button", { name: "Make audio", exact: true }).click();
  const render = page.getByRole("region", { name: "Make audio" });
  await render.getByText("Customize", { exact: true }).click();
  await expect(render.getByLabel("App default (CPU)")).toBeChecked();
  const plan = page.waitForRequest((req) => req.method() === "POST" && req.url().endsWith("/plan"));
  await render.getByRole("button", { name: "Make audio" }).click();
  expect((await plan).postDataJSON().device).toBe("cpu");

  await page.getByRole("button", { name: "Settings", exact: true }).click();
  await expect(settings.getByLabel("Workspace")).toHaveValue("D:\\Audiobooks");
  await expect(settings.getByLabel("Helper path")).toHaveValue("D:\\Scribe\\helper.exe");
});

test("a missing helper leaves its path editable and Retry usable", async ({ page }) => {
  await installApi(page);
  await page.goto("/?helper=missing");
  await page.getByRole("button", { name: "Settings", exact: true }).click();
  const settings = page.getByRole("region", { name: "Settings" });
  await settings.getByLabel("Helper path").fill("D:\\Scribe\\helper.exe");
  await settings.getByRole("button", { name: "Save desktop settings" }).click();
  await expect(settings).toContainText("Select Retry to start the helper");
  await page.getByRole("button", { name: "Retry", exact: true }).click();
  await expect(settings.getByRole("checkbox", { name: "Keep awake while making audio" })).toBeVisible();
});
