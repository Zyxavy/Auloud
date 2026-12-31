import { readFileSync } from "node:fs";
import { expect, test, type Page } from "@playwright/test";
import { installApi, silentWav } from "./helpers.ts";

const fixture = (name: string) => JSON.parse(readFileSync(new URL(`./fixtures/${name}`, import.meta.url), "utf8"));

const overrides = {
  "GET /api/books": "books-list.json",
  "GET /api/books/book-alice": "book-detail.json",
  "GET /api/books/book-alice/cast": "cast.json",
  "GET /api/books/book-alice/quotes": "quotes.json",
  "GET /api/cast/voices": "voices-kokoro.json",
  "PATCH /api/books/book-alice/cast": "patch-result.json",
};

async function openOverrides(page: Page) {
  await page.goto("/");
  await page.getByRole("button", { name: "Cast", exact: true }).press("Enter");
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).press("Enter");
  await page.getByText("Overrides", { exact: true }).press("Enter");
  await expect(page.getByRole("region", { name: "Overrides" })).toBeVisible();
}

test("lists quotes with the window label and speaker choices", async ({ page }) => {
  await installApi(page, overrides);
  await openOverrides(page);
  await expect(page.getByText("1-2 of 2")).toBeVisible();
  await expect(page.getByText("Chapter 1, paragraph 8, quote 1: Run!")).toBeVisible();
  await expect(page.getByText("was Default female").first()).toBeVisible();
  await expect(page.getByLabel("Speaker for Chapter 1, paragraph 8, quote 1").locator("option")).toHaveText(["Default female", "Narrator"]);
  await page.getByRole("region", { name: "Overrides" }).screenshot({ path: "tests/screenshots/overrides.png" });
});

test("searches across pages and accepts only a reviewed local suggestion", async ({ page }) => {
  const cast = fixture("cast.json");
  cast.stats.push({ ...cast.stats[0], character: "Alice", kind: "character" });
  await installApi(page, {
    ...overrides,
    "GET /api/books/book-alice/cast": { body: cast },
    "POST /api/books/book-alice/quotes/1/8/1/suggest": {
      body: { suggested_speaker: "Alice", evidence: "Alice", elapsed_ms: 123 },
    },
  });
  const suggestions: unknown[] = [];
  const patches: unknown[] = [];
  page.on("request", (req) => {
    if (req.method() === "POST" && req.url().endsWith("/suggest")) suggestions.push(req.postDataJSON());
    if (req.method() === "PATCH") patches.push(req.postDataJSON());
  });
  await openOverrides(page);
  await page.getByLabel("Search quotes").fill("Run!");
  const searched = page.waitForRequest((req) => new URL(req.url()).searchParams.get("search") === "Run!");
  await page.getByLabel("Search quotes").press("Enter");
  await searched;
  const filtered = page.waitForRequest((req) => new URL(req.url()).searchParams.get("speaker") === "default_female");
  await page.getByLabel("Current speaker").selectOption("default_female");
  expect(new URL((await filtered).url()).searchParams.get("page")).toBe("1");
  const ask = page.getByRole("button", { name: "Suggest speaker for Chapter 1, paragraph 8, quote 1" });
  await expect(ask).toHaveCount(0);
  await page.getByLabel("Local speaker suggestions (experimental)").check();
  expect(suggestions).toEqual([]);
  await ask.click();
  await expect(page.getByText(/Suggested speaker: Alice/)).toBeVisible();
  expect(suggestions).toEqual([{ expected_mtime: cast.mtime, text: "Run!", model: "qwen2.5:3b" }]);
  await page.getByRole("button", { name: "Dismiss", exact: true }).click();
  expect(patches).toEqual([]);
  await ask.click();
  await page.getByRole("button", { name: "Accept suggestion" }).click();
  await expect.poll(() => patches).toEqual([{
    expected_mtime: cast.mtime,
    ops: [{ op: "add_override", chapter: 1, block: 8, quote: 1, speaker: "Alice" }],
  }]);
});

test("keyboard only: pick a speaker, Override, Clear, Add match", async ({ page }) => {
  const cast = fixture("cast.json");
  cast.stats.push({ ...cast.stats[0], character: "Alice", kind: "character" });
  await installApi(page, { ...overrides, "GET /api/books/book-alice/cast": { body: cast } });
  const ops: unknown[] = [];
  page.on("request", (req) => req.method() === "PATCH" && ops.push(req.postDataJSON().ops));
  await openOverrides(page);
  await page.getByLabel("Speaker for Chapter 1, paragraph 8, quote 1").focus();
  await page.keyboard.type("Alice");
  await page.keyboard.press("Tab");
  await page.keyboard.press("Enter"); // Override
  await expect.poll(() => ops).toEqual([[{ op: "add_override", chapter: 1, block: 8, quote: 1, speaker: "Alice" }]]);
  await page.keyboard.press("Tab");
  await page.keyboard.press("Enter"); // Clear
  await expect.poll(() => ops.length).toBe(2);
  expect(ops[1]).toEqual([{ op: "remove_override", chapter: 1, block: 8, quote: 1 }]);
  await page.getByText("Match quotes with a regular expression").press("Enter");
  await page.getByLabel("Match", { exact: true }).fill(" ^Run ");
  await page.getByRole("button", { name: "Add match" }).click();
  await expect.poll(() => ops.length).toBe(3);
  expect(ops[2]).toEqual([{ op: "add_override", match: "^Run", speaker: "narrator" }]);
});

test("starts with low confidence, and changing the filter resets paging", async ({ page }) => {
  const asked: string[] = [];
  await installApi(page, overrides);
  const q = fixture("quotes.json");
  await page.route("http://127.0.0.1:8137/api/books/book-alice/quotes?*", (route) => {
    const url = new URL(route.request().url());
    asked.push(url.search);
    const body = { ...q, total: 250, page: Number(url.searchParams.get("page")), per_page: 100 };
    return route.fulfill({ status: 200, headers: { "Access-Control-Allow-Origin": route.request().headers()["origin"] ?? "*" }, contentType: "application/json", body: JSON.stringify(body) });
  });
  await openOverrides(page);
  await expect(page.getByLabel("Low confidence only")).toBeChecked();
  await expect(page.getByText("1-100 of 250")).toBeVisible();
  expect(asked[0]).toBe("?confidence=low&page=1");
  await expect(page.getByRole("button", { name: "Prev" })).toBeDisabled();
  await page.getByRole("button", { name: "Next" }).click();
  await expect(page.getByText("101-200 of 250")).toBeVisible();
  await page.getByRole("button", { name: "Next" }).click();
  await expect(page.getByText("201-250 of 250")).toBeVisible();
  await expect(page.getByRole("button", { name: "Next" })).toBeDisabled();
  await page.getByLabel("Low confidence only").uncheck();
  await expect(page.getByText("1-100 of 250")).toBeVisible();
  expect(asked.at(-1)).toBe("?confidence=all&page=1");
});

test("a failed load offers Retry", async ({ page }) => {
  await installApi(page, { ...overrides, "GET /api/books/book-alice/quotes": { status: 404, body: { file: "script.json", rule: "draft-missing", message: "no script" } } });
  await openOverrides(page);
  await expect(page.getByRole("button", { name: "Retry" })).toBeVisible();
});

test("a generic role needs a valid speaker before Override", async ({ page }) => {
  await installApi(page, overrides);
  const ops: unknown[] = [];
  page.on("request", (req) => req.method() === "PATCH" && ops.push(req.postDataJSON().ops));
  await openOverrides(page);
  await expect(page.getByLabel("Speaker for Chapter 1, paragraph 8, quote 1")).toHaveValue("default_female");
  await expect(page.getByRole("button", { name: "Override Chapter 1, paragraph 8, quote 1" })).toBeDisabled();
  await page.getByLabel("Speaker for Chapter 1, paragraph 8, quote 1").selectOption("narrator");
  await page.getByRole("button", { name: "Override Chapter 1, paragraph 8, quote 1" }).click();
  await expect.poll(() => ops).toEqual([[{ op: "add_override", chapter: 1, block: 8, quote: 1, speaker: "narrator" }]]);
});

test("reviews a quote in context, plays the saved cast and shows affected chapters", async ({ page }) => {
  const scenePath = "/api/books/book-alice/quotes/1/8/1/scene";
  const cast = fixture("patch-result.json");
  cast.affected.chapters = [1, 3];
  await installApi(page, { ...overrides, "PATCH /api/books/book-alice/cast": { body: cast } });
  const played: unknown[] = [];
  await page.route(`http://127.0.0.1:8137${scenePath}`, async (route) => {
    const request = route.request();
    const headers = {
      "Access-Control-Allow-Origin": request.headers()["origin"] ?? "*",
      "Access-Control-Allow-Headers": "X-Auloud-Token, Content-Type",
    };
    if (request.method() === "OPTIONS") return route.fulfill({ status: 204, headers });
    if (request.method() === "POST") {
      played.push(request.postDataJSON());
      return route.fulfill({ headers, contentType: "audio/wav", body: silentWav() });
    }
    return route.fulfill({ headers, json: {
      title: "The chase", mtime: cast.mtime,
      lines: [
        { text: "The rabbit turned.", speaker: "narrator", selected: false },
        { text: "Run!", speaker: "default_female", selected: true },
      ],
    } });
  });
  await openOverrides(page);
  const review = page.getByRole("button", { name: "Review scene for quote Chapter 1, paragraph 8, quote 1" });
  await review.focus();
  await page.keyboard.press("Enter");
  await expect(review).toHaveAttribute("aria-expanded", "true");
  await expect(page.getByText("The rabbit turned.")).toBeVisible();
  await expect(page.getByText("Selected quote")).toBeVisible();
  await page.getByRole("button", { name: "Play preview" }).click();
  await expect.poll(() => played).toEqual([{ expected_mtime: cast.mtime }]);
  await expect(page.getByText("Playing preview.")).toBeVisible();
  await page.getByLabel("Speaker for Chapter 1, paragraph 8, quote 1").selectOption("narrator");
  await page.getByRole("button", { name: "Override Chapter 1, paragraph 8, quote 1" }).click();
  await expect(page.getByText("Cast changes saved. Make audio again for chapters 1, 3.")).toBeVisible();
  await expect(page.getByRole("button", { name: "Play preview" })).toBeVisible();
  await review.click();
  await expect(page.getByText("The rabbit turned.")).toHaveCount(0);
});

test("a failed refetch keeps the old page and offers Retry", async ({ page }) => {
  await installApi(page, overrides);
  await openOverrides(page);
  await page.route("http://127.0.0.1:8137/api/books/book-alice/quotes?*", (route) =>
    route.fulfill({ status: 500, headers: { "Access-Control-Allow-Origin": route.request().headers()["origin"] ?? "*" }, contentType: "application/json", body: JSON.stringify({ file: "", rule: "boom", message: "boom" }) }),
  );
  await page.getByLabel("Low confidence only").uncheck();
  await expect(page.getByRole("button", { name: "Retry" })).toBeVisible();
  await expect(page.getByText("Chapter 1, paragraph 8, quote 1: Run!")).toBeVisible();
});

test("a Clear that empties the last page steps back to the last non-empty page", async ({ page }) => {
  await installApi(page, overrides);
  const q = fixture("quotes.json");
  let total = 101;
  await page.route("http://127.0.0.1:8137/api/books/book-alice/quotes?*", (route) => {
    const n = Number(new URL(route.request().url()).searchParams.get("page"));
    const body = { ...q, total, page: n, per_page: 100, quotes: n * 100 - 99 > total ? [] : q.quotes };
    return route.fulfill({ status: 200, headers: { "Access-Control-Allow-Origin": route.request().headers()["origin"] ?? "*" }, contentType: "application/json", body: JSON.stringify(body) });
  });
  await openOverrides(page);
  await page.getByRole("button", { name: "Next" }).click();
  await expect(page.getByText("101-101 of 101")).toBeVisible();
  total = 100; // the Clear drops the only quote on page 2
  await page.getByRole("button", { name: "Clear Chapter 1, paragraph 8, quote 1" }).click();
  await expect(page.getByText("1-100 of 100")).toBeVisible();
});
