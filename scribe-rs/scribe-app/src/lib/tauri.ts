// Tauri bridge with a browser fallback: without the shell, commands go to the mock.
import { invoke as tauriInvoke } from "@tauri-apps/api/core";
import { listen as tauriListen, type UnlistenFn } from "@tauri-apps/api/event";

const inShell = () => typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;

export async function invoke<T>(cmd: string, args?: Record<string, unknown>): Promise<T> {
  if (inShell()) return tauriInvoke<T>(cmd, args);
  return (await import("./tauri-mock.ts")).mockInvoke(cmd) as T;
}

export async function listen(event: string, handler: () => void): Promise<UnlistenFn> {
  return inShell() ? tauriListen(event, handler) : () => {};
}
