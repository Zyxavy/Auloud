// Wire shape of the `helper_connection` command and the `helper-state` event.
export type HelperState = "starting" | "running" | "missing" | "crashed" | "version_mismatch";

export interface HelperConnection {
  state: HelperState;
  base_url: string | null;
  token: string | null;
  detail: string | null;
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
