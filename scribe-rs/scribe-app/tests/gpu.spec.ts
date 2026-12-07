import { expect, test, type Page } from "@playwright/test";
import type { GpuStatus } from "../src/lib/api/types.ts";
import { installApi } from "./helpers.ts";

const base: GpuStatus = {
  detected: true, name: "GPU 0: NVIDIA Test", overlay: "none",
  overlay_dir: "C:/Users/Test/AppData/Local/Auloud/gpu-overlay",
  active: false, restart_required: false, license_url: "https://docs.nvidia.com/cuda/eula/index.html",
};
const cors = { "Access-Control-Allow-Origin": "*" };

async function settings(page: Page) {
  await page.goto("/");
  await page.getByRole("button", { name: "Settings", exact: true }).click();
  return page.getByRole("group", { name: "GPU rendering" });
}

test("absent GPU explains why setup is unavailable", async ({ page }) => {
  await installApi(page);
  const panel = await settings(page);
  await expect(panel.getByText("No NVIDIA GPU detected.")).toBeVisible();
  await expect(panel.getByRole("button", { name: "Install GPU support" })).toHaveCount(0);
});

test("setup requires license acceptance and reports progress until restart", async ({ page }) => {
  await installApi(page);
  await page.addInitScript(() => {
    window.addEventListener("auloud:gpu-restarted", () => document.documentElement.setAttribute("data-gpu-restarted", "true"));
  });
  let state = { ...base };
  let accepted: unknown;
  let finish!: () => void;
  const waiting = new Promise<void>((resolve) => { finish = resolve; });
  await page.route("**/api/gpu", (route) => route.request().method() === "GET"
    ? route.fulfill({ headers: cors, json: state }) : route.fallback());
  await page.route("**/api/gpu/setup", (route) => {
    if (route.request().method() !== "POST") return route.fallback();
    accepted = route.request().postDataJSON();
    return route.fulfill({ status: 202, headers: cors, json: { id: "gpu-test", kind: "gpu-setup", state: "running" } });
  });
  await page.route("**/api/jobs/gpu-test", (route) => route.request().method() === "GET"
    ? route.fulfill({ headers: cors, json: { id: "gpu-test", kind: "gpu-setup", state: "done" } })
    : route.fallback());
  await page.route("**/api/jobs/gpu-test/events", async (route) => {
    if (route.request().method() !== "GET") return route.fallback();
    await waiting;
    await route.fulfill({
      headers: cors, contentType: "text/event-stream",
      body: 'id: 1\ndata: {"event":"gpu_download"}\n\nid: 2\ndata: {"event":"gpu_install"}\n\nid: 3\ndata: {"event":"gpu_done","restart_required":true}\n\n',
    });
  });

  const panel = await settings(page);
  await expect(panel.getByRole("link", { name: "Read the NVIDIA CUDA license" })).toHaveAttribute("href", base.license_url);
  const install = panel.getByRole("button", { name: "Install GPU support" });
  await expect(install).toBeDisabled();
  await panel.screenshot({ path: "tests/screenshots/gpu-settings.png" });
  const license = panel.getByRole("checkbox");
  await license.focus();
  await page.keyboard.press("Space");
  await page.keyboard.press("Tab");
  await expect(install).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(panel.getByRole("progressbar", { name: "GPU setup progress" })).toBeVisible();
  expect(accepted).toEqual({ accept_license: true });
  state = { ...base, overlay: "installed", restart_required: true };
  finish();
  const restart = panel.getByRole("button", { name: "Restart helper" });
  await expect(restart).toBeVisible();
  state = { ...state, active: true, restart_required: false };
  await restart.click();
  await expect(page.locator("html")).toHaveAttribute("data-gpu-restarted", "true");
  await expect(panel.getByText("GPU support is installed.")).toBeVisible();
});

test("broken overlay can be removed and the helper can return to CPU", async ({ page }) => {
  await installApi(page);
  let state: GpuStatus = { ...base, overlay: "broken" };
  await page.route("**/api/gpu", (route) => {
    const method = route.request().method();
    if (method === "DELETE") {
      state = { ...state, overlay: "none", restart_required: true };
      return route.fulfill({ headers: cors, json: { overlay: "none" } });
    }
    if (method === "GET") return route.fulfill({ headers: cors, json: state });
    return route.fallback();
  });
  const panel = await settings(page);
  await expect(panel.getByText("GPU support is incomplete. Reinstall or remove it.")).toBeVisible();
  await panel.getByRole("button", { name: "Remove GPU support" }).click();
  await expect(panel.getByText("Restart the helper to return to CPU rendering.")).toBeVisible();
});

test("the wizard offers the same license gate on the device step", async ({ page }) => {
  await installApi(page, { "GET /api/gpu": { body: base } });
  await page.goto("/?setup=missing");
  const wizard = page.getByRole("region", { name: "First-run setup" });
  await wizard.getByRole("button", { name: "Continue" }).click();
  await wizard.getByRole("button", { name: "Next", exact: true }).click();
  const panel = wizard.getByRole("group", { name: "GPU rendering" });
  await expect(panel.getByText(base.name!)).toBeVisible();
  await expect(panel.getByRole("button", { name: "Install GPU support" })).toBeDisabled();
});
