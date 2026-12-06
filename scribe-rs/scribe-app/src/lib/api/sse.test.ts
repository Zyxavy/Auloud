import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { configure } from "./client.ts";
import { createSseParser, streamEvents } from "./sse.ts";

const sample = readFileSync(new URL("../../../tests/fixtures/events-sample.txt", import.meta.url), "utf8");

test("events-sample.txt: 27 events, ids 1..27 increasing, same as scribe-client", () => {
  const events = createSseParser().push(sample);
  assert.equal(events.length, 27);
  assert.deepEqual(events.map((e) => e.id), Array.from({ length: 27 }, (_, i) => i + 1));
  assert.equal(events[0].data.event, "sentence");
  assert.equal(events[25].data.event, "chapter_done");
  assert.equal(events[26].data.event, "build_done");
});

test("heartbeats skipped, bad id fails loudly", () => {
  const p = createSseParser();
  assert.deepEqual(p.push(': ping\n\nid: 4\ndata: {"event":"x"}\n\n: ping\n\n').map((e) => e.id), [4]);
  assert.throws(() => p.push("id: oops\ndata: {}\n\n"));
});

test("data without id fails loudly", () => {
  assert.throws(() => createSseParser().push('data: {"event":"x"}\n'));
});

test("CRLF and a line split across chunks", () => {
  const p = createSseParser();
  assert.equal(p.push('id: 1\r\ndata: {"eve').length, 0);
  assert.deepEqual(p.push('nt":"a"}\r\n\r\n').map((e) => e.id), [1]);
});

test("streamEvents sends the token and Last-Event-ID and reads chunked bytes", async () => {
  configure({ base_url: "http://127.0.0.1:8137", token: "tok" });
  let seen: { url: string; headers: Headers } | undefined;
  globalThis.fetch = (async (url: string, init: RequestInit) => {
    seen = { url, headers: new Headers(init.headers) };
    const bytes = new TextEncoder().encode(sample);
    const stream = new ReadableStream<Uint8Array>({
      start(c) {
        for (let i = 0; i < bytes.length; i += 37) c.enqueue(bytes.slice(i, i + 37));
        c.close();
      },
    });
    return new Response(stream, { status: 200 });
  }) as typeof fetch;
  const ids: number[] = [];
  for await (const ev of streamEvents("job-1", { lastEventId: 5 })) ids.push(ev.id);
  assert.equal(ids.length, 27);
  assert.equal(seen?.url, "http://127.0.0.1:8137/api/jobs/job-1/events");
  assert.equal(seen?.headers.get("X-Auloud-Token"), "tok");
  assert.equal(seen?.headers.get("Last-Event-ID"), "5");
});

test("streamEvents throws the JSON error for a missing job", async () => {
  globalThis.fetch = (async () =>
    new Response('{"file":"j","rule":"job-not-found","message":"nope"}', { status: 404 })) as typeof fetch;
  await assert.rejects(async () => {
    for await (const _ of streamEvents("j")) void _;
  }, /job-not-found/);
});
