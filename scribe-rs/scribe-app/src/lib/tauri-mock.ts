// Browser stand-in for the Tauri commands (Playwright and `npm run dev` without the shell).
import type { HelperConnection } from "./helper.ts";
import type { ModelFile, ModelProgress, ModelReport, ModelRequest, ShellSettings } from "./tauri.ts";

// `?helper=missing|crashed|version_mismatch` starts halted; restart_helper then recovers.
let halted = new URLSearchParams(globalThis.location?.search).get("helper");

const MOCK_DETAIL: Record<string, string> = {
  missing: "no helper found; set the helper path in Settings",
  crashed: "the helper died 3 times",
  version_mismatch: "helper speaks api 2, app needs 1",
};

let shellSettings: ShellSettings = { workspace: "Demo workspace", device: "auto", helper_path: "" };

export function mockInvoke(cmd: string, args?: Record<string, unknown>): unknown {
  switch (cmd) {
    case "shell_settings":
      return shellSettings;
    case "save_shell_settings":
      shellSettings = { ...args?.input as ShellSettings };
      return shellSettings;
    case "models_cancel":
      mockModelCancelled = true;
      return null;
    case "restart_helper":
      halted = null;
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
  { name: "voices-v1.0.bin", size: 28214398, status: "unpinned", actual_size: 10 },
];

export async function mockModels(request: ModelRequest, onProgress: (progress: ModelProgress) => void): Promise<ModelReport | null> {
  let note = "";
  if (request.action !== "verify") {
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
