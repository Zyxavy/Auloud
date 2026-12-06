import { expect, test } from "@playwright/test";
import { installApi } from "./helpers.ts";

test("first run works by keyboard and saves the chosen render device", async ({ page }) => {
  await installApi(page);
  await page.goto("/?setup=missing");
  const setup = page.getByRole("region", { name: "First-run setup" });
  await expect(setup.getByRole("heading", { name: "Welcome to Auloud Scribe" })).toBeVisible();
  await setup.getByRole("button", { name: "Continue" }).focus();
  await page.keyboard.press("Enter");
  await expect(setup.getByRole("heading", { name: "Set up Kokoro models" })).toBeFocused();
  await expect(setup.getByRole("button", { name: "Sideload kokoro-v1.0.onnx" })).toBeVisible();
  await setup.screenshot({ path: "tests/screenshots/setup.png" });
  await setup.getByRole("button", { name: "Next", exact: true }).focus();
  await page.keyboard.press("Enter");
  await expect(setup.getByRole("heading", { name: "Choose a render device" })).toBeFocused();
  await page.keyboard.press("Tab");
  await expect(setup.getByLabel("Default render device")).toBeFocused();
  await page.keyboard.press("ArrowDown");
  await expect(setup.getByLabel("Default render device")).toHaveValue("cpu");
  await setup.getByRole("button", { name: "Back", exact: true }).click();
  await setup.getByRole("button", { name: "Next", exact: true }).click();
  await expect(setup.getByLabel("Default render device")).toHaveValue("cpu");
  await setup.getByRole("button", { name: "Finish" }).focus();
  await page.keyboard.press("Enter");
  await expect(page.getByRole("button", { name: "Add book" })).toBeVisible();
  await page.getByRole("button", { name: "Settings", exact: true }).click();
  await expect(page.getByRole("region", { name: "Settings" }).getByLabel("Default render device")).toHaveValue("cpu");
});

test("Skip leaves an active wizard download accessible through Models", async ({ page }) => {
  await installApi(page);
  await page.clock.install();
  await page.goto("/?setup=missing");
  const setup = page.getByRole("region", { name: "First-run setup" });
  await setup.getByRole("button", { name: "Continue" }).click();
  await setup.getByRole("button", { name: "Download kokoro-v1.0.onnx" }).click();
  await expect(setup.getByRole("progressbar")).toBeVisible();
  await setup.getByRole("button", { name: "Skip" }).click();
  await expect(page.getByRole("button", { name: "Add book" })).toBeVisible();
  await page.getByRole("button", { name: "Models", exact: true }).click();
  const models = page.getByRole("region", { name: "Models", exact: true });
  await models.getByRole("button", { name: "Cancel download" }).click();
  await page.clock.fastForward(6000);
  await expect(models).toContainText("Download cancelled");
  await page.getByRole("button", { name: "Settings", exact: true }).click();
  await page.getByRole("button", { name: "First-run wizard" }).click();
  await expect(setup.getByRole("heading", { name: "Welcome to Auloud Scribe" })).toBeVisible();
});
