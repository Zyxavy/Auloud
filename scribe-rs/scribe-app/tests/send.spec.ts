import { readFileSync } from "node:fs";
import { expect, test, type Page } from "@playwright/test";
import { installApi, type Answer } from "./helpers.ts";

const fixture = (name: string) => JSON.parse(readFileSync(new URL("./fixtures/" + name, import.meta.url), "utf8"));
const bundle = fixture("validate.json").bundles[0];

async function open(page: Page, extra: Record<string, Answer> = {}) {
  await installApi(page, {
    "GET /api/books": "books-list.json",
    "POST /api/books/book-alice/validate": "validate.json",
    "POST /api/books/book-alice/receipts": { body: { current: true } },
    "GET /api/books/book-alice": { body: { ...fixture("book-detail.json"), id: "book-alice", bundles: [bundle] } },
    ...extra,
  });
  await page.goto("/");
  await page.getByRole("button", { name: "Alice's Adventures in Wonderland", exact: true }).focus();
  await page.keyboard.press("Space");
  await page.getByRole("navigation").getByRole("button", { name: "Send to tablet", exact: true }).click();
  return page.getByRole("region", { name: "Send to tablet" });
}

test("send from the keyboard and clear the pairing code", async ({ page }) => {
  const send = await open(page);
  await send.getByLabel("Tablet address").focus();
  await page.keyboard.type("192.168.1.5");
  await page.keyboard.press("Tab");
  await page.keyboard.press("Space");
  await page.keyboard.press("Tab");
  await page.keyboard.type("012345");
  expect(await send.getByLabel("Pairing code").evaluate((input: HTMLInputElement) => input.validationMessage)).toBe("");
  await page.keyboard.press("Tab");
  await expect(send.getByRole("button", { name: "Send over Wi-Fi" })).toBeFocused();
  const receipt = page.waitForRequest((req) => req.method() === "POST" && req.url().endsWith("/receipts"));
  await page.keyboard.press("Enter");
  expect((await receipt).postDataJSON()).toEqual({
    book_id: bundle.id, bundle: bundle.path, revision: bundle.revision,
    destination: "192.168.1.5", status: "received", title: "demo bundle",
  });
  await expect(send).toContainText("Received demo bundle");
  await expect(send.getByLabel("Pairing code")).toHaveValue("");
  await send.screenshot({ path: "tests/screenshots/send.png" });
});

test("Wi-Fi refuses a failed selection even when a different bundle passes", async ({ page }) => {
  const send = await open(page, {
    "POST /api/books/book-alice/validate": { body: {
      ...fixture("validate.json"),
      bundles: [{ ...bundle, valid: false }, { ...bundle, path: "bundles/other" }],
    } },
  });
  await send.getByLabel("Tablet address").fill("192.168.1.5");
  await send.getByLabel("Pairing code").fill("012345");
  await send.getByRole("checkbox", { name: /checked this address/ }).check();
  await send.getByRole("button", { name: "Send over Wi-Fi" }).click();
  await expect(send).toContainText("The selected audiobook did not pass its checks");
  await expect(send.getByLabel("Pairing code")).toHaveValue("");
});

test("another book reuses the tablet address with a blank pairing code", async ({ page }) => {
  const send = await open(page, {
    "GET /api/books/book-moby": { body: { ...fixture("book-detail.json"), id: "book-moby", bundles: [bundle] } },
  });
  await send.getByLabel("Tablet address").fill("192.168.1.5");
  await send.getByLabel("Pairing code").fill("012345");
  await page.getByLabel("Active book").selectOption("book-moby");
  await expect(send.getByLabel("Tablet address")).toHaveValue("192.168.1.5");
  await expect(send.getByLabel("Pairing code")).toHaveValue("");
});

test("copy uses the selected bundle and reports verified completion", async ({ page }) => {
  const send = await open(page, {
    "GET /api/drives": { body: { drives: [{ path: "E:\\", removable: true }] } },
    "POST /api/books/book-alice/transfer": { status: 202, body: { job_id: "copy-1" } },
  });
  await send.getByRole("button", { name: "Find removable drives" }).click();
  await send.getByLabel("Removable drive").selectOption("E:\\");
  await expect(send.getByLabel("Destination folder")).toHaveValue("E:\\");
  const request = page.waitForRequest((req) => req.method() === "POST" && req.url().endsWith("/transfer"));
  await send.getByRole("button", { name: "Copy audiobook" }).click();
  expect((await request).postDataJSON()).toEqual({ destination: "E:\\", bundle: bundle.path, force: false });
  await expect(send).toContainText("Starting copy");

  let state = "running";
  await page.route("**/api/jobs", (route) => route.fulfill({
    headers: { "Access-Control-Allow-Origin": "*" },
    json: { jobs: [{
      id: "copy-1", book_id: "book-alice", kind: "transfer", state,
      bytes_total: 256, bytes_copied: state === "running" ? 128 : 256,
      summary: { cached: 0, rendered: 0, audio_ms: 0, wall_s: 1 },
    }] },
  }));
  await expect(send).toContainText("128 of 256 bytes copied", { timeout: 7000 });
  state = "done";
  await expect(send).toContainText("Copy verified", { timeout: 7000 });
});

test("Wi-Fi progress and receipt follow the original book across selection changes", async ({ page }) => {
  const send = await switchDuringSend(page);
  await page.evaluate(() => window.dispatchEvent(new Event("auloud:close-requested")));
  await expect(page.getByRole("dialog")).toContainText("Wi-Fi send");
  await page.getByRole("button", { name: "Stay" }).click();
  await page.clock.fastForward(1000);
  await expect(page.getByText(/Wi-Fi · .*Received demo bundle/)).toBeVisible();
  await page.getByLabel("Active book").selectOption("book-alice");
  await expect(send).toContainText("Received demo bundle");
});

async function switchDuringSend(page: Page) {
  await page.clock.install();
  const send = await open(page, {
    "GET /api/books/book-moby": { body: { ...fixture("book-detail.json"), id: "book-moby", bundles: [bundle] } },
  });
  await send.getByLabel("Tablet address").fill("192.168.1.5");
  await send.getByLabel("Pairing code").fill("012345");
  await send.getByRole("checkbox", { name: /checked this address/ }).check();
  await page.clock.pauseAt(new Date(await page.evaluate(() => Date.now()) + 1000));
  await send.getByRole("button", { name: "Send over Wi-Fi" }).click();
  await expect(send).toContainText("Zipping bundle");
  await page.getByLabel("Active book").selectOption("book-moby");
  await expect(page.getByText(/Wi-Fi · .*Zipping bundle/)).toBeVisible();
  return send;
}

test("cancel an active send from another book", async ({ page }) => {
  await switchDuringSend(page);
  await page.getByRole("button", { name: "Cancel Wi-Fi send" }).click();
  await page.clock.fastForward(1000);
  await expect(page.getByText(/Wi-Fi send cancelled/)).toBeVisible();
  await expect(page.getByRole("button", { name: "Cancel Wi-Fi send" })).toHaveCount(0);
});

test("Find tablet is opt-in, fills IP:port, and clears pairing code and confirmation", async ({ page }) => {
  await page.addInitScript(() => {
    (globalThis as Record<string, unknown>).__discoverTablets = [
      { address: "192.168.1.42", port: 8765, device_name: "Galaxy Tab A7" },
      { address: "192.168.1.50", port: 8766, device_name: "Tab E" },
    ];
  });
  const send = await open(page);
  expect(await page.evaluate(() => (globalThis as { __discoverTabletsCalls?: number }).__discoverTabletsCalls ?? 0)).toBe(0);

  await send.getByLabel("Tablet address").fill("192.168.1.5");
  await send.getByRole("checkbox", { name: /checked this address/ }).check();
  await send.getByLabel("Pairing code").fill("012345");

  await send.getByRole("button", { name: "Find tablet" }).click();

  const list = send.getByRole("list", { name: "Found tablets" });
  await expect(list.getByRole("button", { name: "Galaxy Tab A7 (192.168.1.42:8765)" })).toBeVisible();
  await expect(list.getByRole("button", { name: "Tab E (192.168.1.50:8766)" })).toBeVisible();
  expect(await page.evaluate(() => (globalThis as { __discoverTabletsCalls?: number }).__discoverTabletsCalls ?? 0)).toBe(1);

  await list.getByRole("button", { name: "Galaxy Tab A7 (192.168.1.42:8765)" }).click();
  await expect(send.getByLabel("Tablet address")).toHaveValue("192.168.1.42:8765");
  await expect(send.getByLabel("Pairing code")).toHaveValue("");
  await expect(send.getByRole("checkbox", { name: /checked this address/ })).not.toBeChecked();
  expect(await page.evaluate(() => (globalThis as { __sendCalls?: number }).__sendCalls ?? 0)).toBe(0);

  await send.getByRole("checkbox", { name: /checked this address/ }).check();
  await send.getByLabel("Pairing code").fill("654321");
  const receipt = page.waitForRequest((req) => req.method() === "POST" && req.url().endsWith("/receipts"));
  await send.getByRole("button", { name: "Send over Wi-Fi" }).click();
  expect((await receipt).postDataJSON()).toEqual({
    book_id: bundle.id,
    bundle: bundle.path,
    revision: bundle.revision,
    destination: "192.168.1.42:8765",
    status: "received",
    title: "demo bundle",
  });
});

test("Find tablet keeps manual address entry working on empty results and errors", async ({ page }) => {
  await page.addInitScript(() => {
    (globalThis as Record<string, unknown>).__discoverTablets = [];
  });
  const send = await open(page);
  await send.getByRole("button", { name: "Find tablet" }).click();
  await expect(send).toContainText("No tablets found on this network");
  await expect(send.getByLabel("Tablet address")).toBeEditable();

  await page.evaluate(() => {
    (globalThis as Record<string, unknown>).__discoverTablets = "mDNS unavailable";
  });
  await send.getByRole("button", { name: "Find tablet" }).click();
  await expect(send).toContainText("Could not look for tablets. Enter the tablet address manually.");

  await send.getByLabel("Tablet address").fill("192.168.1.77:8765");
  await send.getByRole("checkbox", { name: /checked this address/ }).check();
  await send.getByLabel("Pairing code").fill("112233");
  const receipt = page.waitForRequest((req) => req.method() === "POST" && req.url().endsWith("/receipts"));
  await send.getByRole("button", { name: "Send over Wi-Fi" }).click();
  expect((await receipt).postDataJSON().destination).toBe("192.168.1.77:8765");
});
