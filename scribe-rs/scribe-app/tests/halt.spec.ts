import { expect, test } from "@playwright/test";
import { installApi } from "./helpers.ts";

const cases = [
  ["missing", "No helper connected.", /no helper found/],
  ["crashed", "Helper crashed.", /died 3 times/],
  ["version_mismatch", "Helper speaks a contract this app does not know.", /api 2, app needs 1: upgrade one side/],
] as const;

for (const [state, title, reason] of cases) {
  test(`halt screen for ${state} shows why and offers Retry`, async ({ page }) => {
    await installApi(page);
    await page.goto(`/?helper=${state}`);
    await expect(page.getByRole("heading", { name: title })).toBeVisible();
    await expect(page.getByRole("alert")).toHaveText(reason);
    await expect(page.getByRole("button", { name: "Retry" })).toBeVisible();
    await expect(page.getByRole("list", { name: "Books" })).toHaveCount(0);
    await page.screenshot({ path: `tests/screenshots/halt-${state}.png` });
  });
}

test("keyboard only: Tab to Retry, Enter recovers the helper", async ({ page }) => {
  await installApi(page);
  await page.goto("/?helper=crashed");
  await page.getByRole("button", { name: "Restart helper" }).focus();
  await page.keyboard.press("Tab");
  await expect(page.getByRole("button", { name: "Retry" })).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(page.getByRole("banner").getByRole("status")).toHaveText("Helper running at http://127.0.0.1:8137");
  await expect(page.getByRole("heading", { name: "Helper crashed." })).toHaveCount(0);
});
