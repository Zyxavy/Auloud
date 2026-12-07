// Wire shape of the `helper_connection` command and the `helper-state` event.
export type HelperState = "starting" | "running" | "missing" | "crashed" | "version_mismatch";

export interface HelperConnection {
  state: HelperState;
  base_url: string | null;
  token: string | null;
  detail: string | null;
}

export interface Halt {
  title: string;
  reason: string;
}

/** Title and reason for the screens shown while the helper is not running (titles match the egui halt screens). */
export function haltView(conn: HelperConnection): Halt | null {
  switch (conn.state) {
    case "missing":
      return { title: "No helper connected.", reason: conn.detail ?? "unknown reason" };
    case "crashed":
      return { title: "Helper crashed.", reason: conn.detail ?? "unknown reason" };
    case "version_mismatch":
      return {
        title: "Helper speaks a contract this app does not know.",
        reason: `${conn.detail ?? "versions differ"}: upgrade one side so both agree (docs/api.md), then Retry`,
      };
    default:
      return null;
  }
}

/** Text for the status line. Never includes the token. */
export function describeState(conn: HelperConnection): string {
  switch (conn.state) {
    case "starting":
      return "Starting the helper";
    case "running":
      return `Helper running at ${conn.base_url ?? "unknown address"}`;
    case "missing":
      return `Helper not found: ${conn.detail ?? "unknown reason"}`;
    case "crashed":
      return `Helper stopped: ${conn.detail ?? "unknown reason"}`;
    case "version_mismatch":
      return `Helper version does not match: ${conn.detail ?? "update needed"}`;
  }
}
