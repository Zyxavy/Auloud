// Browser stand-in for the Tauri commands (Playwright and `npm run dev` without the shell).
import type { HelperConnection } from "./helper.ts";
import type { DiscoveredTablet, ModelFile, ModelProgress, ModelReport, ModelRequest, ShellSettings } from "./tauri.ts";

type MockGlobals = {
  __quitCalls?: number;
  __sendCalls?: number;
  __discoverTabletsCalls?: number;
  __discoverTablets?:
    | DiscoveredTablet[]
    | string
    | Error
    | (() => DiscoveredTablet[] | Promise<DiscoveredTablet[]>);
};

// `?helper=missing|crashed|version_mismatch` starts halted; restart_helper then recovers.
const query = new URLSearchParams(globalThis.location?.search);
let halted = query.get("helper");

const MOCK_DETAIL: Record<string, string> = {
  missing: "no helper found; set the helper path in Settings",
  crashed: "the helper died 3 times",
  version_mismatch: "helper speaks api 2, app needs 1",
};

const DEFAULT_TABLETS: DiscoveredTablet[] = [
  { address: "192.168.1.42", port: 8765, device_name: "Galaxy Tab A7" },
];

let shellSettings: ShellSettings = { workspace: "Demo workspace", device: "auto", helper_path: "" };

let sendCancelled = false;

export async function mockSend(onProgress: (phase: string) => void) {
  const globals = globalThis as MockGlobals;
  globals.__sendCalls = (globals.__sendCalls ?? 0) + 1;
  sendCancelled = false;
  onProgress("Zipping bundle…");
  await new Promise((resolve) => setTimeout(resolve, 500));
  if (sendCancelled) throw "Wi-Fi send cancelled";
}

function mockDiscoverTablets(): DiscoveredTablet[] | Promise<DiscoveredTablet[]> {
  const globals = globalThis as MockGlobals;
  globals.__discoverTabletsCalls = (globals.__discoverTabletsCalls ?? 0) + 1;
  const override = globals.__discoverTablets;
  if (typeof override === "function") return override();
  if (Array.isArray(override)) return override;
  if (typeof override === "string" || override instanceof Error) return Promise.reject(override);
  const mode = query.get("tablets");
  if (mode === "empty") return [];
  if (mode === "error") return Promise.reject("Could not scan the local network");
  return DEFAULT_TABLETS;
}

export function mockInvoke(cmd: string, args?: Record<string, unknown>): unknown {
  switch (cmd) {
    case "tablet_address": return "";
    case "discover_tablets": return mockDiscoverTablets();
    case "setup_needed":
      return query.get("setup") === "missing";
    case "licenses":
      return {
        folder: "Demo install/licenses",
        texts: ["AGPL-3.0-or-later.txt", "MIT.txt"],
        documents: [
          { title: "Notice", body: "Auloud Scribe\n<script>License text is plain text.</script>" },
          { title: "Third-party components", body: "In a source tree run scribe/dev/gen_licenses.py." },
          { title: "Written offer of Corresponding Source", body: "Corresponding Source is available with the release." },
        ],
      };
    case "shell_settings":
      return shellSettings;
    case "save_shell_settings":
      shellSettings = { ...args?.input as ShellSettings };
      return shellSettings;
    case "cancel_send":
      sendCancelled = true;
      return null;
    case "models_cancel":
      mockModelCancelled = true;
      return null;
    case "restart_helper":
      halted = null;
      return null;
    case "restart_gpu_helper":
      window.dispatchEvent(new Event("auloud:gpu-restarted"));
      return null;
    case "quit_app":
      (globalThis as { __quitCalls?: number }).__quitCalls = ((globalThis as { __quitCalls?: number }).__quitCalls ?? 0) + 1;
      return null;
    case "helper_connection": {
      const conn: HelperConnection = halted
        ? { state: halted as HelperConnection["state"], base_url: null, token: null, detail: MOCK_DETAIL[halted] ?? null }
        : { state: "running", base_url: "http://127.0.0.1:8137", token: "test-token", detail: null };
      return conn;
    }
    default:
      return null;
  }
}

let mockModelCancelled = false;
const mockModelFiles: ModelFile[] = [
  { name: "kokoro-v1.0.onnx", size: 325505369, status: "missing" },
  query.has("emptyModels")
    ? { name: "voices-v1.0.bin", size: 28214398, status: "missing" }
    : { name: "voices-v1.0.bin", size: 28214398, status: "unpinned", actual_size: 10 },
];

export async function mockModels(request: ModelRequest, onProgress: (progress: ModelProgress) => void): Promise<ModelReport | null> {
  let note = "";
  if (request.action === "download_missing") {
    mockModelCancelled = false;
    const missing = mockModelFiles.filter((file) => file.status === "missing");
    const total = missing.reduce((sum, file) => sum + file.size, 0);
    let downloaded = 0;
    for (const file of missing) {
      onProgress({ downloaded: downloaded + file.size / 2, total });
      await new Promise((resolve) => setTimeout(resolve, 5000));
      if (mockModelCancelled) {
        note = "Download cancelled";
        break;
      }
      downloaded += file.size;
      mockModelFiles[mockModelFiles.indexOf(file)] = { ...file, status: "pinned" };
    }
  } else if (request.action !== "verify") {
    const file = mockModelFiles[request.index];
    if (request.action === "sideload") return null;
    if (request.action === "download") {
      mockModelCancelled = false;
      onProgress({ downloaded: file.size / 2, total: file.size });
      await new Promise((resolve) => setTimeout(resolve, 5000));
      if (mockModelCancelled) {
        note = "Download cancelled";
      } else {
        mockModelFiles[request.index] = { name: file.name, size: file.size, status: "pinned" };
        note = file.name + " ready (pinned)";
      }
    } else {
      mockModelFiles[request.index] = { name: file.name, size: file.size, status: "missing" };
      note = file.name + " deleted";
    }
  }
  return {
    folder: "Demo workspace/models",
    license: "Models: Apache-2.0 (https://huggingface.co/hexgrad/Kokoro-82M)",
    files: [...mockModelFiles],
    note,
    error: null,
  };
}
