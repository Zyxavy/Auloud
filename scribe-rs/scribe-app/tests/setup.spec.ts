import { expect, test } from "@playwright/test";
import { installApi, silentWav } from "./helpers.ts";

test("first run downloads both files, then resumes just the missing file after cancel", async ({ page }) => {
  await installApi(page);
  await page.clock.install();
  await page.goto("/?setup=missing&emptyModels");
  const setup = page.getByRole("region", { name: "First-run setup" });
  await setup.getByRole("button", { name: "Continue" }).click();
  const download = setup.getByRole("button", { name: "Download missing files" });
  await download.click();
  await expect(setup.getByRole("progressbar")).toHaveAttribute("max", "353719767");
  await page.clock.fastForward(5500);
  await setup.getByRole("button", { name: "Cancel download" }).click();
  await page.clock.fastForward(5500);
  await expect(setup).toContainText("Download cancelled");
  await expect(setup.getByText("Verified", { exact: false })).toHaveCount(1);
  await expect(setup.getByRole("button", { name: "Play test sample" })).toHaveCount(0);
  await download.click();
  await expect(setup.getByRole("progressbar")).toHaveAttribute("max", "28214398");
  await page.clock.fastForward(5500);
  await expect(download).toHaveCount(0);
  await expect(setup.getByRole("button", { name: "Play test sample" })).toBeVisible();
});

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
  await expect(setup.getByRole("heading", { name: "Choose a device" })).toBeFocused();
  await page.keyboard.press("Tab");
  await expect(setup.getByLabel("Default device")).toBeFocused();
  await page.keyboard.press("ArrowDown");
  await expect(setup.getByLabel("Default device")).toHaveValue("cpu");
  await setup.getByRole("button", { name: "Back", exact: true }).click();
  await setup.getByRole("button", { name: "Next", exact: true }).click();
  await expect(setup.getByLabel("Default device")).toHaveValue("cpu");
  await setup.getByRole("button", { name: "Finish" }).focus();
  await page.keyboard.press("Enter");
  await expect(page.getByRole("button", { name: "Add book" })).toBeVisible();
  await page.getByRole("button", { name: "Settings", exact: true }).click();
  await expect(page.getByRole("region", { name: "Settings" }).getByLabel("Default device")).toHaveValue("cpu");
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

test("verified models unlock a test sample that plays when its job finishes", async ({ page }) => {
  await installApi(page, {
    "POST /api/voices/af_heart/sample": { body: { cached: false, job_id: "sample-1" } },
  });
  let ready = false;
  await page.route("**/api/jobs/sample-1", (route) => {
    ready = true;
    return route.fulfill({ headers: { "Access-Control-Allow-Origin": "*" }, json: { state: "done" } });
  });
  await page.route("**/api/voices/af_heart.wav", (route) => route.fulfill({
    headers: { "Access-Control-Allow-Origin": "*" },
    ...(ready ? { contentType: "audio/wav", body: silentWav() } : {
      status: 409,
      json: { file: "af_heart.wav", rule: "sample-missing", message: "No sample yet" },
    }),
  }));
  await page.clock.install();
  await page.goto("/?setup=missing");
  const setup = page.getByRole("region", { name: "First-run setup" });
  await setup.getByRole("button", { name: "Continue" }).click();
  await expect(setup.getByRole("button", { name: "Play test sample" })).toHaveCount(0);
  for (const name of ["kokoro-v1.0.onnx", "voices-v1.0.bin"]) {
    await setup.getByRole("button", { name: `Download ${name}` }).click();
    await expect(setup.getByRole("progressbar")).toBeVisible();
    await page.clock.fastForward(6000);
    await expect(setup).toContainText(`${name} ready (pinned)`);
  }
  await setup.getByRole("button", { name: "Play test sample" }).click();
  await expect(setup.getByRole("button", { name: "Stop test sample" })).toBeVisible();
  await expect(setup).toContainText("Playing test sample.");
  await setup.getByRole("button", { name: "Stop test sample" }).click();
  await expect(setup.getByRole("button", { name: "Play test sample" })).toBeVisible();
});
