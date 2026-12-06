// Browser stand-in for the Tauri commands (Playwright and `npm run dev` without the shell).
import type { HelperConnection } from "./helper.ts";

export function mockInvoke(cmd: string): unknown {
  switch (cmd) {
    case "helper_connection": {
      const conn: HelperConnection = {
        state: "running",
        base_url: "http://127.0.0.1:8137",
        token: "test-token",
        detail: null,
      };
      return conn;
    }
    default:
      return null;
  }
}
