// One native WebView2 action per invocation. The parent owns the benchmark clock.
const { chromium } = require("@playwright/test");
const { setTimeout: delay } = require("node:timers/promises");

const [port, chapters, device, action, jobId] = process.argv.slice(2);
let step = "validate arguments";

async function connect() {
  const deadline = Date.now() + 60_000;
  while (Date.now() < deadline) {
    try {
      return await chromium.connectOverCDP(`http://127.0.0.1:${port}`, { timeout: 2_000 });
    } catch {
      await delay(200);
    }
  }
  throw new Error("WebView2 startup timed out");
}

async function timedClick(button) {
  await button.click({ trial: true });
  step = "wait for benchmark start";
  console.log("READY");
  for await (const chunk of process.stdin) {
    if (chunk.includes(10)) {
      step = `click ${action}`;
      await button.click();
      return;
    }
  }
  throw new Error("Missing start signal");
}

async function main() {
  if (!/^\d+$/.test(port) || !["render", "pause", "resume", "quit"].includes(action)) {
    throw new Error("Invalid port or action");
  }
  step = "connect to desktop";
  const browser = await connect();
  try {
    const context = browser.contexts()[0];
    const page = context.pages()[0] ?? await context.waitForEvent("page", { timeout: 60_000 });
    page.setDefaultTimeout(60_000);
    if (action === "quit") {
      step = "quit desktop";
      await page.evaluate(() => { window.__TAURI_INTERNALS__.invoke("quit_app"); });
      return;
    }
    if (action !== "render") {
      step = `find ${action} control`;
      if (!jobId || !/^[A-Za-z0-9_-]{1,64}$/.test(jobId)) throw new Error("Invalid job ID");
      await timedClick(page.locator(`#job-${action}-${jobId}`));
      return;
    }
    step = "open benchmark book";
    await page.getByRole("button", { name: "Books", exact: true }).click();
    await page.getByRole("radio", { name: /Range Benchmark/ }).check();
    const form = page.getByRole("region", { name: "Make audio" });
    step = "set device and range";
    await form.getByRole("radio", { name: device, exact: true }).check();
    await form.getByRole("textbox", { name: "Chapters (range)" }).fill(chapters);
    step = "check plan";
    await form.getByRole("button", { name: "Check plan" }).click();
    await form.getByLabel("Plan").waitFor();
    await timedClick(form.getByRole("button", { name: "Make audio" }));
    step = "open jobs";
    await page.getByRole("button", { name: "Jobs", exact: true }).click();
  } finally {
    await browser.close();
  }
}

main().catch((error) => {
  // Playwright diagnostics can contain the book's accessible text.
  console.error(`Desktop benchmark failed to ${step} (${error.name})`);
  process.exitCode = 1;
});
