import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { ApiError, configure, del, get, parseError, patch, post, put } from "./client.ts";

const TOKEN = "secret-token-123";
const fixture = (name: string) => JSON.parse(readFileSync(new URL(`../../../tests/fixtures/${name}`, import.meta.url), "utf8"));

configure({ base_url: "http://127.0.0.1:8137", token: TOKEN });

function stubFetch(status: number, body: string) {
  const calls: { url: string; init: RequestInit }[] = [];
  globalThis.fetch = (async (url: string, init: RequestInit) => {
    calls.push({ url, init });
    return new Response(body, { status });
  }) as typeof fetch;
  return calls;
}

for (const name of ["error-400-job.json", "error-404-book.json"]) {
  test(`shaped error envelope: ${name}`, () => {
    const { status, body } = fixture(name);
    const err = parseError(status, JSON.stringify(body));
    assert.equal(err.status, status);
    assert.equal(err.rule, body.rule);
    assert.equal(err.file, body.file);
    assert.match(err.message, new RegExp(body.rule));
  });
}

test("middleware {detail} body (403) is synthesized", () => {
  const { status, body } = fixture("error-403.json");
  const err = parseError(status, JSON.stringify(body));
  assert.equal(err.rule, "http-403");
  assert.equal(err.file, "http");
  assert.match(err.message, /forbidden/);
});

test("unshaped body is truncated to 300 chars", () => {
  assert.equal(parseError(500, "x".repeat(1000)).message.length, "http: http-500: ".length + 300);
});

test("token header on every method, JSON body only when given", async () => {
  const calls = stubFetch(200, "{}");
  await get("/api/health");
  await post("/api/books/x/build", { chapters: "1" });
  await put("/api/settings", { keep_awake: true });
  await patch("/api/books/x/cast", { ops: [] });
  await del("/api/books/x");
  assert.deepEqual(calls.map((c) => c.init.method), ["GET", "POST", "PUT", "PATCH", "DELETE"]);
  for (const c of calls) {
    assert.equal(new Headers(c.init.headers).get("X-Auloud-Token"), TOKEN);
    assert.ok(c.url.startsWith("http://127.0.0.1:8137/api/"));
  }
  assert.equal(calls[0].init.body, undefined);
  assert.equal(calls[1].init.body, '{"chapters":"1"}');
  assert.equal(new Headers(calls[1].init.headers).get("Content-Type"), "application/json");
});

test("non-2xx throws ApiError from the envelope", async () => {
  const { status, body } = fixture("error-404-book.json");
  stubFetch(status, JSON.stringify(body));
  await assert.rejects(get("/api/books/no-such-book"), (e: unknown) => e instanceof ApiError && e.rule === "book-not-found" && e.status === 404);
});

test("transport failure becomes an ApiError without details", async () => {
  globalThis.fetch = (async () => {
    throw new TypeError(`connect failed ${TOKEN}`);
  }) as typeof fetch;
  await assert.rejects(get("/api/health"), (e: unknown) => e instanceof ApiError && e.status === 0 && !String(e).includes(TOKEN));
});

test("ApiError text never contains the token, even when the server echoes it", () => {
  const err = parseError(403, JSON.stringify({ file: TOKEN, rule: "r", message: `bad token ${TOKEN}` }));
  for (const text of [err.message, String(err), JSON.stringify(err), err.file, err.rule]) {
    assert.ok(!text.includes(TOKEN), text);
  }
});

test("configure refuses non-loopback urls and a missing token", () => {
  assert.throws(() => configure({ base_url: "http://example.com:8137", token: "t" }));
  assert.throws(() => configure({ base_url: "http://localhost:8137", token: "t" }));
  assert.throws(() => configure({ base_url: "http://127.0.0.1.evil.com", token: "t" }));
  assert.throws(() => configure({ base_url: "http://127.0.0.1:8137", token: null }));
});
