// SSE reader over fetch (EventSource cannot send the token header, api.md section 1).
import { authedFetch, parseError } from "./client.ts";
import type { JobEventData } from "./types.ts";

export interface SseEvent {
  id: number;
  data: JobEventData;
}

/** Incremental parser: `id:` then `data:` per event; comments and blank lines skipped. */
export function createSseParser() {
  let buffer = "";
  let pendingId: number | null = null;
  return {
    push(chunk: string): SseEvent[] {
      buffer += chunk;
      const lines = buffer.split("\n");
      buffer = lines.pop() ?? "";
      const events: SseEvent[] = [];
      for (const line of lines) {
        const text = line.trim();
        if (text === "" || text.startsWith(":")) continue;
        if (text.startsWith("id:")) {
          const id = Number(text.slice(3).trim());
          if (!/^\d+$/.test(text.slice(3).trim())) throw new Error("bad event id");
          pendingId = id;
        } else if (text.startsWith("data:")) {
          if (pendingId === null) throw new Error("data without id");
          events.push({ id: pendingId, data: JSON.parse(text.slice(5).trim()) as JobEventData });
          pendingId = null;
        }
        // Unknown fields are ignored (forward-compatible framing).
      }
      return events;
    },
  };
}

/** Stream a job's events; ends when the server closes. Resume with `lastEventId`. */
export async function* streamEvents(
  jobId: string,
  opts: { lastEventId?: number; signal?: AbortSignal } = {},
): AsyncGenerator<SseEvent> {
  const headers: Record<string, string> = { Accept: "text/event-stream" };
  if (opts.lastEventId !== undefined) headers["Last-Event-ID"] = String(opts.lastEventId);
  const res = await authedFetch(`/api/jobs/${encodeURIComponent(jobId)}/events`, { headers, signal: opts.signal });
  if (!res.ok) throw parseError(res.status, await res.text());
  if (!res.body) return;
  const parser = createSseParser();
  const decoder = new TextDecoder();
  const reader = res.body.getReader();
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) return;
      yield* parser.push(decoder.decode(value, { stream: true }));
    }
  } finally {
    // Close the connection when the consumer stops early or the parser throws.
    await reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}
