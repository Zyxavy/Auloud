import { expect, test } from "@playwright/test";
import { installApi, silentWav } from "./helpers.ts";

test("first run downloads both files, then resumes just the missing file after cancel", async ({ page }) => {
  await installApi(page);
  await page.clock.install();
  await page.goto("/?setup=missing&emptyModels");
  const setup = page.getByRole("region", { name: "First-run setup" });
  await setup.getByRole("button", { name: "Continue" }).click();
  const download = setup.getByRole("button", { name: "Download voices", exact: true });
  await download.click();
  await expect(setup.getByRole("progressbar")).toHaveAttribute("max", "353719767");
  await page.clock.fastForward(5500);
  await expect(setup.getByRole("progressbar")).toHaveAttribute("value", "339612568");
  await setup.getByRole("button", { name: "Cancel download" }).click();
  await page.clock.fastForward(5500);
  await expect(setup).toContainText("Download cancelled");
  await expect(setup.getByRole("button", { name: "Next" })).toBeDisabled();
  await setup.getByRole("button", { name: "Retry download" }).click();
  await expect(setup.getByRole("progressbar")).toHaveAttribute("max", "28214398");
  await page.clock.fastForward(5500);
  await expect(download).toHaveCount(0);
  await expect(setup.getByRole("button", { name: "Play sample" })).toBeVisible();
});

test("keyboard setup requires verified voices and imports the first book immediately", async ({ page }) => {
  await installApi(page, {
    "GET /api/books": "books-list.json",
    "GET /api/books/book-alice": "book-detail.json",
    "POST /api/books/upload": { body: { book_id: "book-alice", filename: "book.epub", status: "drafting" } },
  });
  await page.clock.install();
  await page.goto("/?setup=missing&emptyModels");
  const setup = page.getByRole("region", { name: "First-run setup" });
  await setup.getByRole("button", { name: "Continue" }).press("Enter");
  await expect(setup.getByRole("heading", { name: "Set up voices" })).toBeFocused();
  await expect(setup.getByRole("button", { name: "Next" })).toBeDisabled();
  await expect(setup.getByRole("button", { name: /Finish|Add book/ })).toHaveCount(0);
  await expect(setup.getByText("kokoro-v1.0.onnx")).toBeHidden();
  await setup.screenshot({ path: "tests/screenshots/setup.png" });
  await setup.getByText("Already have the files?").click();
  await expect(setup.getByRole("button", { name: "Sideload kokoro-v1.0.onnx" })).toBeVisible();
  await setup.getByRole("button", { name: "Download voices", exact: true }).press("Enter");
  await expect(setup.getByRole("progressbar")).toHaveAttribute("max", "353719767");
  await page.clock.fastForward(5500);
  await expect(setup.getByRole("progressbar")).toHaveAttribute("value", "339612568");
  await page.clock.fastForward(5500);
  await expect(setup.getByRole("heading", { name: "Play a sample" })).toBeFocused();
  await setup.getByRole("button", { name: "Next" }).press("Enter");
  await expect(setup.getByRole("heading", { name: "Add your first book" })).toBeFocused();
  await setup.getByRole("button", { name: "Add book" }).press("Enter");
  await expect(page.getByRole("status").filter({ hasText: "Added book.epub" })).toBeVisible();
  await page.getByRole("button", { name: "Settings", exact: true }).click();
  await expect(page.getByRole("region", { name: "Settings" }).getByLabel("Default device")).toHaveValue("auto");
});

test("Skip leaves an active wizard download accessible through Models", async ({ page }) => {
  await installApi(page);
  await page.clock.install();
  await page.goto("/?setup=missing");
  const setup = page.getByRole("region", { name: "First-run setup" });
  await setup.getByRole("button", { name: "Continue" }).click();
  await setup.getByRole("button", { name: "Download voices", exact: true }).click();
  await expect(setup.getByRole("progressbar")).toHaveAttribute("max", /\d+/);
  await setup.getByRole("button", { name: "Skip" }).click();
  await expect(page.getByRole("button", { name: "Add book" })).toBeVisible();
  await page.getByRole("button", { name: "Resume setup" }).click();
  await setup.getByRole("button", { name: "Continue" }).click();
  await expect(setup.getByRole("progressbar")).toBeVisible();
  await setup.getByRole("button", { name: "Skip for now" }).click();
  await page.getByRole("button", { name: "Models", exact: true }).click();
  const models = page.getByRole("region", { name: "Models", exact: true });
  await models.getByRole("button", { name: "Cancel download" }).click();
  await page.clock.fastForward(6000);
  await expect(models).toContainText("Download cancelled");
  await page.getByRole("button", { name: "Settings", exact: true }).click();
  await page.getByRole("button", { name: "First-run wizard" }).click();
  await expect(setup.getByRole("heading", { name: "Welcome to Auloud Scribe" })).toBeVisible();
});

test("verified models unlock a sample that plays when its job finishes", async ({ page }) => {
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
  await expect(setup.getByRole("button", { name: "Play sample" })).toHaveCount(0);
  await setup.getByText("Already have the files?").click();
  for (const name of ["kokoro-v1.0.onnx", "voices-v1.0.bin"]) {
    await setup.getByRole("button", { name: `Download ${name}` }).click();
    await expect(setup.getByRole("progressbar")).toHaveAttribute("max", /\d+/);
    await page.clock.fastForward(6000);
    await expect(setup.getByRole("progressbar")).toHaveCount(0);
  }
  await setup.getByRole("button", { name: "Play sample" }).click();
  await expect(setup.getByRole("button", { name: "Stop sample" })).toBeVisible();
  await expect(setup).toContainText("Playing sample.");
  await setup.getByRole("button", { name: "Stop sample" }).click();
  await expect(setup.getByRole("button", { name: "Play sample" })).toBeVisible();
});
