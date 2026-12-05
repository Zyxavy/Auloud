// Helper API client. The token lives only in this module's variable: never in
// storage, URLs, logs or error text (docs/api.md section 1).
import type { ErrorBody } from "./types.ts";

const TOKEN_HEADER = "X-Auloud-Token";

let baseUrl = "";
let token = "";

/** Error from the helper or the transport; its text never contains the token. */
export class ApiError extends Error {
  status: number;
  file: string;
  rule: string;

  constructor(status: number, body: ErrorBody) {
    super(redact(`${body.file}: ${body.rule}: ${body.message}`));
    this.name = "ApiError";
    this.status = status;
    this.file = redact(body.file);
    this.rule = redact(body.rule);
  }
}

function redact(text: string): string {
  return token ? text.split(token).join("[redacted]") : text;
}

/** Set the connection from a `helper_connection` answer. The helper only serves loopback. */
export function configure(conn: { base_url: string | null; token: string | null }): void {
  const url = new URL(conn.base_url ?? "");
  if (url.protocol !== "http:" || (url.hostname !== "127.0.0.1" && url.hostname !== "localhost")) {
    throw new Error("refusing non-loopback helper url");
  }
  if (!conn.token) throw new Error("missing helper token");
  baseUrl = url.origin;
  token = conn.token;
}

/** Shaped body, else `{detail}` (auth/Host middleware), else a synthesized one (truncated). */
export function parseError(status: number, text: string): ApiError {
  let json: unknown;
  try {
    json = JSON.parse(text);
  } catch {
    json = null;
  }
  const obj = (json && typeof json === "object" ? json : {}) as Record<string, unknown>;
  if (typeof obj.message === "string" && obj.message !== "") {
    return new ApiError(status, {
      file: typeof obj.file === "string" ? obj.file : "",
      rule: typeof obj.rule === "string" ? obj.rule : "",
      message: obj.message,
    });
  }
  const message = typeof obj.detail === "string" ? obj.detail : text.slice(0, 300);
  return new ApiError(status, { file: "http", rule: `http-${status}`, message });
}

/** fetch with the token header. Callers pass an `/api/...` path. */
export async function authedFetch(path: string, init: RequestInit = {}): Promise<Response> {
  if (!token) throw new Error("helper connection not configured");
  const headers = new Headers(init.headers);
  headers.set(TOKEN_HEADER, token);
  try {
    return await globalThis.fetch(baseUrl + path, { ...init, headers, redirect: "error" });
  } catch (err) {
    if (err instanceof DOMException && err.name === "AbortError") throw err;
    throw new ApiError(0, { file: "http", rule: "transport", message: "helper unreachable" });
  }
}

export async function request<T>(method: string, path: string, body?: unknown): Promise<T> {
  const init: RequestInit = { method };
  if (body !== undefined) {
    init.body = JSON.stringify(body);
    init.headers = { "Content-Type": "application/json" };
  }
  const res = await authedFetch(path, init);
  const text = await res.text();
  if (!res.ok) throw parseError(res.status, text);
  return (text ? JSON.parse(text) : undefined) as T;
}

export const get = <T>(path: string) => request<T>("GET", path);
export const post = <T>(path: string, body?: unknown) => request<T>("POST", path, body);
export const put = <T>(path: string, body?: unknown) => request<T>("PUT", path, body);
export const patch = <T>(path: string, body?: unknown) => request<T>("PATCH", path, body);
export const del = <T>(path: string) => request<T>("DELETE", path);
