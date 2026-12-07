import { expect, test } from "@playwright/test";
import { installApi } from "./helpers.ts";

test("licenses can be opened by keyboard while the helper is down", async ({ page }) => {
  await installApi(page);
  await page.goto("/?helper=missing");
  await page.getByRole("button", { name: "Settings", exact: true }).focus();
  await page.keyboard.press("Enter");
  const settings = page.getByRole("region", { name: "Settings" });
  await settings.getByLabel("Workspace").fill("D:\Draft settings");
  await settings.getByRole("button", { name: "Licenses", exact: true }).focus();
  await page.keyboard.press("Enter");
  const licenses = page.getByRole("region", { name: "Licenses" });
  await expect(licenses.getByRole("heading", { name: "Notice" })).toBeVisible();
  await expect(licenses).toContainText("AGPL-3.0-or-later.txt, MIT.txt");
  await expect(licenses).toContainText("<script>License text is plain text.</script>");
  await expect(licenses.locator("script")).toHaveCount(0);
  await expect(licenses).toContainText("scribe/dev/gen_licenses.py");
  await expect(licenses.getByRole("heading", { name: "Written offer of Corresponding Source" })).toBeVisible();
  await licenses.screenshot({ path: "tests/screenshots/licenses.png" });
  await licenses.getByRole("button", { name: "Back to Settings" }).click();
  await expect(settings.getByLabel("Workspace")).toHaveValue("D:\Draft settings");
});
