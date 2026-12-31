import { expect, test } from "@playwright/test";
import { installApi, silentWav } from "./helpers.ts";

test("keyboard access, engine changes, and queued samples", async ({ page }) => {
  await installApi(page, {
    "GET /api/cast/voices": "voices-kokoro.json",
    "GET /api/voices/piper_demo.wav": {
      status: 409,
      body: { file: "piper_demo.wav", rule: "sample-missing", message: "no clip yet" },
    },
    "POST /api/voices/piper_demo/sample": { status: 202, body: { job_id: "sample-1" } },
  });
  await page.route((url) => url.pathname === "/api/cast/voices" && url.searchParams.get("engine") === "piper", (route) =>
    route.fulfill({
      headers: { "Access-Control-Allow-Origin": "*" },
      json: { engine: "piper", details: [{ name: "piper_demo", locale: "en_US", gender: "female" }], sample_text: "Sample text." },
    }),
  );
  await page.goto("/");
  await page.getByRole("button", { name: "Models", exact: true }).focus();
  await page.keyboard.press("Tab");
  await expect(page.getByRole("button", { name: "Voices", exact: true })).toBeFocused();
  await page.keyboard.press("Enter");
  const voices = page.getByRole("region", { name: "Voices" });
  await expect(voices.getByRole("button", { name: "Play Heart · American English · Female" })).toBeVisible();
  await voices.getByLabel("Engine").selectOption("piper");
  await expect(voices.getByRole("list")).toContainText("en-US · Female");
  await expect(voices.getByRole("button", { name: "Play Heart · American English · Female" })).toHaveCount(0);
  const request = page.waitForRequest((req) => req.method() === "POST" && req.url().endsWith("/piper_demo/sample"));
  await voices.getByRole("button", { name: "Play piper_demo" }).focus();
  await page.keyboard.press("Enter");
  expect((await request).postDataJSON()).toEqual({ engine: "piper" });
  await expect(voices).toContainText("Sample queued.");
  await voices.screenshot({ path: "tests/screenshots/voices.png" });
});

test("play a cached WAV and stop the sample", async ({ page }) => {
  await installApi(page, { "GET /api/cast/voices": "voices-kokoro.json" });
  await page.route("**/api/voices/af_heart.wav", (route) => route.fulfill({
    headers: { "Access-Control-Allow-Origin": "*" },
    contentType: "audio/wav",
    body: silentWav(),
  }));
  await page.goto("/");
  await page.getByRole("button", { name: "Voices", exact: true }).click();
  const voices = page.getByRole("region", { name: "Voices" });
  const wav = page.waitForRequest((request) => request.url().endsWith("/af_heart.wav"));
  await voices.getByRole("button", { name: "Play Heart · American English · Female" }).click();
  expect((await wav).headers()["x-auloud-token"]).toBe("test-token");
  await expect(voices).toContainText("Playing Heart · American English · Female");
  await voices.getByRole("button", { name: "Stop", exact: true }).click();
  await expect(voices.getByRole("button", { name: "Stop", exact: true })).toHaveCount(0);
  await expect(voices.getByRole("alert")).toHaveCount(0);
});
