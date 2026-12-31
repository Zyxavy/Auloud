import { readFileSync } from "node:fs";
import { expect, test, type Page } from "@playwright/test";
import { installApi, silentWav } from "./helpers.ts";

const API = "http://127.0.0.1:8137";
const fixture = (name: string) => JSON.parse(readFileSync(new URL(`./fixtures/${name}`, import.meta.url), "utf8"));

const overrides = {
  "GET /api/books": "books-list.json",
  "GET /api/books/book-alice": "book-detail.json",
  "GET /api/books/book-alice/cast": "cast.json",
  "GET /api/books/book-alice/quotes": "quotes.json",
  "GET /api/cast/voices": "voices-kokoro.json",
};

const castStatus = (page: Page) => page.getByRole("region", { name: "Cast" }).getByRole("status");

async function openCast(page: Page) {
  await page.goto("/");
  await page.getByRole("button", { name: "Cast", exact: true }).press("Enter");
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).press("Enter");
  await expect(page.getByRole("table", { name: "Cast" })).toBeVisible();
}

test("cast table lists each character with voice, speed and lines", async ({ page }) => {
  await installApi(page, overrides);
  await openCast(page);
  await expect(page.getByRole("row")).toHaveCount(4); // header plus three characters
  await expect(page.getByRole("cell", { name: "Narrator", exact: true })).toBeVisible();
  await expect(page.getByLabel("Voice for narrator")).toHaveValue("am_onyx");
  await expect(page.getByLabel("Voice for narrator").locator("option:checked")).toHaveText("Onyx · American English · Male");
  await expect(page.getByLabel("Search quotes")).toBeHidden();
  await expect(page.getByRole("button", { name: "Load report" })).toBeHidden();
  await expect(page.getByLabel("Speed for narrator")).toHaveValue("1");
  await expect(page.getByText("50 lines, 0 min")).toBeVisible();
  await expect(page.getByLabel("First person")).toHaveValue("narrator");
  await page.getByRole("region", { name: "Cast", exact: true }).screenshot({ path: "tests/screenshots/cast.png" });
});

test("150 rows render", async ({ page }) => {
  const big = fixture("cast.json");
  big.stats = Array.from({ length: 150 }, (_, i) => ({ ...big.stats[0], character: `char${i}`, kind: "character" }));
  await installApi(page, { ...overrides, "GET /api/books/book-alice/cast": { body: big } });
  await openCast(page);
  await expect(page.getByRole("row")).toHaveCount(151);
});

test("keyboard: change a voice and a speed, each sends one PATCH with the mtime guard", async ({ page }) => {
  await installApi(page, { ...overrides, "PATCH /api/books/book-alice/cast": "patch-result.json" });
  const patches: { token: string | undefined; body: unknown }[] = [];
  page.on("request", (req) => {
    if (req.method() === "PATCH") patches.push({ token: req.headers()["x-auloud-token"], body: req.postDataJSON() });
  });
  await openCast(page);
  const voice = page.getByLabel("Voice for narrator");
  await voice.focus();
  await voice.selectOption("am_adam");
  await expect(page.getByRole("status").filter({ hasText: "Cast changes saved" })).toBeVisible();
  const speed = page.getByLabel("Speed for narrator");
  await speed.focus();
  await page.keyboard.press("Control+A");
  await page.keyboard.type("1.25");
  await page.keyboard.press("Enter");
  await expect.poll(() => patches.length).toBe(2);
  expect(patches[0].token).toBe("test-token");
  expect(patches[0].body).toEqual({
    ops: [{ op: "set_voice", character: "narrator", voice: "am_adam" }],
    expected_mtime: fixture("cast.json").mtime,
  });
  expect((patches[1].body as { ops: unknown[] }).ops).toEqual([{ op: "set_speed", character: "narrator", speed: 1.25 }]);
});

test("a bad speed is refused before any request", async ({ page }) => {
  await installApi(page, overrides);
  let patched = false;
  page.on("request", (req) => (patched ||= req.method() === "PATCH"));
  await openCast(page);
  const speed = page.getByLabel("Speed for narrator");
  await speed.fill("fast");
  await speed.press("Enter");
  await expect(castStatus(page)).toHaveText('speed must be a number above 0 (got "fast")');
  expect(patched).toBe(false);
});

test("first person sends set_first_person", async ({ page }) => {
  const cast = fixture("cast.json");
  cast.stats.push({ ...cast.stats[0], character: "Alice", kind: "character" });
  await installApi(page, { ...overrides, "GET /api/books/book-alice/cast": { body: cast }, "PATCH /api/books/book-alice/cast": "patch-result.json" });
  const ops: unknown[] = [];
  page.on("request", (req) => req.method() === "PATCH" && ops.push(req.postDataJSON().ops));
  await openCast(page);
  await expect(page.getByLabel("First person").locator("option")).toHaveText(["Narrator", "Alice"]);
  await page.getByLabel("First person").selectOption("Alice");
  await expect.poll(() => ops).toEqual([[{ op: "set_first_person", value: "Alice" }]]);
});

test("a stale mtime offers Reload, which refetches the cast", async ({ page }) => {
  await installApi(page, overrides);
  let loads = 0;
  await page.route(`${API}/api/books/book-alice/cast`, async (route) => {
    const req = route.request();
    const cors = { "Access-Control-Allow-Origin": req.headers()["origin"] ?? "*", "Access-Control-Allow-Headers": "X-Auloud-Token, Content-Type", "Access-Control-Allow-Methods": "GET, PATCH" };
    if (req.method() === "OPTIONS") return route.fulfill({ status: 204, headers: cors });
    if (req.method() === "PATCH") {
      const body = { file: "cast.yaml", rule: "conflict", message: "cast.yaml changed on disk", current_mtime: 2, cast: {} };
      return route.fulfill({ status: 409, headers: cors, contentType: "application/json", body: JSON.stringify(body) });
    }
    loads++;
    return route.fulfill({ status: 200, headers: cors, contentType: "application/json", body: JSON.stringify(fixture("cast.json")) });
  });
  await openCast(page);
  await page.getByLabel("Voice for narrator").selectOption("am_adam");
  await expect(castStatus(page)).toContainText("cast.yaml changed on disk");
  await expect(page.getByLabel("Voice for narrator")).toHaveValue("am_onyx");
  await page.getByRole("button", { name: "Reload their version" }).click();
  await expect.poll(() => loads).toBe(2);
  await expect(page.getByRole("button", { name: "Reload their version" })).toHaveCount(0);
});

test("Play fetches the clip with the token and plays it from a blob", async ({ page }) => {
  await installApi(page, overrides);
  const wav = silentWav();
  const tokens: (string | undefined)[] = [];
  await page.route(`${API}/api/voices/am_onyx.wav`, (route) => {
    tokens.push(route.request().headers()["x-auloud-token"]);
    return route.fulfill({ status: 200, headers: { "Access-Control-Allow-Origin": route.request().headers()["origin"] ?? "*" }, contentType: "audio/wav", body: wav });
  });
  await openCast(page);
  await page.getByRole("button", { name: "Play sample for Narrator (Onyx · American English · Male)" }).click();
  await expect.poll(() => tokens).toEqual(["test-token"]);
  await expect(page.getByRole("alert")).toHaveCount(0);
});

test("a missing clip is seeded and says to press Play again", async ({ page }) => {
  await installApi(page, { ...overrides, "POST /api/voices/am_onyx/sample": { status: 202, body: { job_id: "job-sample-1", voices: ["am_onyx"], engine: "kokoro" } } });
  await page.route(`${API}/api/voices/am_onyx.wav`, (route) =>
    route.fulfill({
      status: 409,
      headers: { "Access-Control-Allow-Origin": route.request().headers()["origin"] ?? "*" },
      contentType: "application/json",
      body: JSON.stringify({ file: "am_onyx.wav", rule: "sample-missing", message: "no clip yet" }),
    }),
  );
  await openCast(page);
  await page.getByRole("button", { name: "Play sample for Narrator (Onyx · American English · Male)" }).click();
  await expect(castStatus(page)).toContainText("sample queued (job-sample-1): press Play again");
});

test("an undrafted book says the cast appears after drafting", async ({ page }) => {
  const detail = fixture("book-detail.json");
  detail.drafted = false;
  await installApi(page, { ...overrides, "GET /api/books/book-alice": { body: detail } });
  await page.goto("/");
  await page.getByRole("button", { name: "Cast", exact: true }).press("Enter");
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).press("Enter");
  await expect(page.getByText("Cast appears after drafting.")).toBeVisible();
  await expect(page.getByRole("table", { name: "Cast" })).toHaveCount(0);
});

test("Stop ends playback without an error note", async ({ page }) => {
  await installApi(page, overrides);
  await page.route(`${API}/api/voices/am_onyx.wav`, (route) =>
    route.fulfill({ status: 200, headers: { "Access-Control-Allow-Origin": route.request().headers()["origin"] ?? "*" }, contentType: "audio/wav", body: silentWav() }),
  );
  await openCast(page);
  await page.getByRole("button", { name: "Play sample for Narrator (Onyx · American English · Male)" }).click();
  await page.getByRole("button", { name: "Stop" }).click();
  await expect(page.getByRole("button", { name: "Stop" })).toHaveCount(0);
  await page.waitForTimeout(300);
  await expect(castStatus(page)).toHaveCount(0);
});

test("a clip that will not decode says Could not play", async ({ page }) => {
  await installApi(page, overrides);
  await page.route(`${API}/api/voices/am_onyx.wav`, (route) =>
    route.fulfill({ status: 200, headers: { "Access-Control-Allow-Origin": route.request().headers()["origin"] ?? "*" }, contentType: "audio/wav", body: Buffer.from("not audio") }),
  );
  await openCast(page);
  await page.getByRole("button", { name: "Play sample for Narrator (Onyx · American English · Male)" }).click();
  await expect(castStatus(page)).toContainText("Could not play Onyx");
  await expect(page.getByRole("button", { name: "Stop" })).toHaveCount(0);
});

test("Enter then blur sends one set_speed", async ({ page }) => {
  await installApi(page, { ...overrides, "PATCH /api/books/book-alice/cast": "patch-result.json" });
  let patches = 0;
  page.on("request", (req) => req.method() === "PATCH" && patches++);
  await openCast(page);
  const speed = page.getByLabel("Speed for narrator");
  await speed.fill("1.5");
  await speed.press("Enter");
  await page.keyboard.press("Tab");
  await expect.poll(() => patches).toBe(1);
  await page.waitForTimeout(300);
  expect(patches).toBe(1);
});


test("reviews speech cost before saving and lets the reader cancel", async ({ page }) => {
  const cast = { ...fixture("cast.json"), impact_preview: true };
  await installApi(page, {
    ...overrides,
    "GET /api/books/book-alice/cast": { body: cast },
    "PATCH /api/books/book-alice/cast": "patch-result.json",
  });
  await page.route(API + "/api/books/book-alice/cast?preview=true", async (route) => {
    if (route.request().method() !== "PATCH") return route.fallback();
    await route.fulfill({
      headers: { "Access-Control-Allow-Origin": "*" },
      json: { chapters: [1, 3], sentences: 12, requests: 4, estimated_seconds: 6.3 },
    });
  });
  const saves: string[] = [];
  page.on("request", (r) => {
    if (r.method() === "PATCH" && r.url().endsWith("/cast")) saves.push(r.postData()!);
  });
  await openCast(page);
  const voice = page.getByLabel("Voice for narrator");
  const original = await voice.inputValue();
  await voice.selectOption("am_adam");
  const dialog = page.getByRole("dialog");
  await expect(dialog).toContainText("12 sentences change in chapters 1, 3");
  await expect(dialog).toContainText("4 new speech requests");
  await expect(dialog).toContainText("About 7 seconds");
  await dialog.getByText("Cancel").click();
  await expect(voice).toHaveValue(original);
  expect(saves).toHaveLength(0);
  await voice.selectOption("am_adam");
  await dialog.getByText("Save cast change").click();
  await expect.poll(() => saves.length).toBe(1);
});
