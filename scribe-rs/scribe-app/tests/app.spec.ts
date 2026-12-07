import { expect, test } from "@playwright/test";
import { installApi } from "./helpers.ts";

test("mock path renders the helper state and fixtures are served", async ({ page }) => {
  await installApi(page);
  await page.goto("/");
  await expect(page.getByRole("banner").getByRole("status")).toHaveText("Helper running at http://127.0.0.1:8137");
  await expect(page.getByRole("button", { name: "Restart helper" })).toBeVisible();
  const health = await page.evaluate(async () => {
    const res = await fetch("http://127.0.0.1:8137/api/health", { headers: { "X-Auloud-Token": "test-token" } });
    return res.json();
  });
  expect(health).toEqual({ ok: true });
  await page.screenshot({ path: "tests/screenshots/app.png" });
});
