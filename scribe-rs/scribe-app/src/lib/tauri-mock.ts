// Browser stand-in for the Tauri commands (Playwright and `npm run dev` without the shell).
import type { HelperConnection } from "./helper.ts";

// `?helper=missing|crashed|version_mismatch` starts halted; restart_helper then recovers.
let halted = new URLSearchParams(globalThis.location?.search).get("helper");

const MOCK_DETAIL: Record<string, string> = {
  missing: "no helper found; set the helper path in Settings",
  crashed: "the helper died 3 times",
  version_mismatch: "helper speaks api 2, app needs 1",
};

export function mockInvoke(cmd: string): unknown {
  switch (cmd) {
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
