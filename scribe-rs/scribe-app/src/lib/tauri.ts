// Tauri bridge with a browser fallback: without the shell, commands go to the mock.
import { Channel, invoke as tauriInvoke } from "@tauri-apps/api/core";
import { getCurrentWindow } from "@tauri-apps/api/window";
import { listen as tauriListen, type UnlistenFn } from "@tauri-apps/api/event";

const inShell = () => typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;

export type ShellSettings = { workspace: string; device: "auto" | "cpu" | "cuda"; helper_path: string };
export type LicenseReport = { folder: string; texts: string[]; documents: { title: string; body: string }[] };
export type DiscoveredTablet = { address: string; port: number; device_name: string };

export async function invoke<T>(cmd: string, args?: Record<string, unknown>): Promise<T> {
  if (inShell()) return tauriInvoke<T>(cmd, args);
  return (await import("./tauri-mock.ts")).mockInvoke(cmd, args) as T;
}

type TabletReceipt = { book_id: string; title: string; status: "received" | "updated" | "duplicate" };

export async function sendBundle(bundle: string, expectedId: string, address: string, code: string, onProgress: (phase: string) => void) {
  if (!inShell()) {
    await (await import("./tauri-mock.ts")).mockSend(onProgress);
    return { book_id: expectedId, title: "demo bundle", status: "received" } as const;
  }
  return tauriInvoke<TabletReceipt>("send_bundle", { bundle, expectedId, address, code, progress: new Channel(onProgress) });
}

export type ModelRequest = { action: "verify" } | { action: "download_missing" }
  | { action: "download" | "sideload" | "delete"; index: number };
export type ModelProgress = { downloaded: number; total: number | null };
export type ModelFile = { name: string; size: number } & (
  { status: "missing" } | { status: "pinned" } | { status: "unpinned"; actual_size: number }
);
export type ModelReport = { folder: string; license: string; files: ModelFile[]; note: string; error: string | null };

export async function runModels(request: ModelRequest, onProgress: (progress: ModelProgress) => void) {
  if (!inShell()) return (await import("./tauri-mock.ts")).mockModels(request, onProgress);
  return tauriInvoke<ModelReport | null>("models_run", { request, progress: new Channel(onProgress) });
}

export async function listen(event: string, handler: () => void): Promise<UnlistenFn> {
  return inShell() ? tauriListen(event, handler) : () => {};
}

/**
 * Run `handler` on every window close request; the close itself is always cancelled, so the handler decides
 * (the app quits through the `quit_app` command). Outside the shell the test event `auloud:close-requested` stands in.
 */
export async function onCloseRequested(handler: () => void): Promise<UnlistenFn> {
  if (inShell()) {
    return getCurrentWindow().onCloseRequested((event) => {
      event.preventDefault();
      handler();
    });
  }
  window.addEventListener("auloud:close-requested", handler);
  return () => window.removeEventListener("auloud:close-requested", handler);
}
