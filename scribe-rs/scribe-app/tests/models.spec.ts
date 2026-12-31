import { expect, test } from "@playwright/test";
import { installApi } from "./helpers.ts";

test("reach Models by keyboard, download, and report verification", async ({ page }) => {
  await installApi(page);
  await page.clock.install();
  await page.goto("/");
  await page.getByRole("button", { name: "Jobs", exact: true }).focus();
  await page.keyboard.press("Tab");
  await expect(page.getByRole("button", { name: "Models", exact: true })).toBeFocused();
  await page.keyboard.press("Enter");
  const models = page.getByRole("region", { name: "Models" });
  const download = models.getByRole("button", { name: "Download kokoro-v1.0.onnx" });
  await expect(models).toContainText("Present, does not match the pinned release");
  await download.focus();
  await page.keyboard.press("Enter");
  await expect(models.getByRole("progressbar", { name: "Model download progress" })).toHaveAttribute("max", /\d+/);
  await page.clock.fastForward(6000);
  await expect(models).toContainText("kokoro-v1.0.onnx ready (pinned)");
  await expect(models.getByRole("list", { name: "Kokoro model files" })).toContainText("Verified");
  await models.screenshot({ path: "tests/screenshots/models.png" });
});

test("download stays cancellable after visiting another screen", async ({ page }) => {
  await installApi(page);
  await page.clock.install();
  await page.goto("/");
  const tab = page.getByRole("button", { name: "Models", exact: true });
  await tab.click();
  const models = page.getByRole("region", { name: "Models" });
  await models.getByRole("button", { name: "Download kokoro-v1.0.onnx" }).click();
  await expect(models.getByRole("progressbar", { name: "Model download progress" })).toHaveAttribute("max", /\d+/);
  await page.getByRole("button", { name: "Books", exact: true }).click();
  await page.evaluate(() => window.dispatchEvent(new Event("auloud:close-requested")));
  const guard = page.getByRole("dialog");
  await expect(guard).toContainText("Model download will stop");
  await guard.getByRole("button", { name: "Stay" }).click();
  await tab.click();
  await models.getByRole("button", { name: "Cancel download" }).click();
  await expect(models).toContainText("Cancelling");
  await page.clock.fastForward(6000);
  await expect(models).toContainText("Download cancelled");
  await expect(models.getByRole("button", { name: "Sideload kokoro-v1.0.onnx" })).toBeVisible();
});

test("model deletion requires confirmation", async ({ page }) => {
  await installApi(page);
  await page.goto("/");
  await page.getByRole("button", { name: "Models", exact: true }).click();
  const models = page.getByRole("region", { name: "Models" });
  const remove = models.getByRole("button", { name: "Delete voices-v1.0.bin" });
  await remove.click();
  await expect(models.getByRole("button", { name: "Keep model" })).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(remove).toBeVisible();
  await remove.click();
  await models.getByRole("button", { name: "Confirm delete" }).click();
  await expect(models).toContainText("voices-v1.0.bin deleted");
});
