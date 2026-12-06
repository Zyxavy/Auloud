import assert from "node:assert/strict";
import { test } from "node:test";
import { unframe } from "./picked.ts";

const framed = (name: string, body: number[]) => {
  const n = new TextEncoder().encode(name);
  const out = new Uint8Array(4 + n.length + body.length);
  new DataView(out.buffer).setUint32(0, n.length);
  out.set(n, 4);
  out.set(body, 4 + n.length);
  return out.buffer;
};

test("unframe splits the name from the bytes", () => {
  const got = unframe(framed("é.epub", [1, 2, 3]));
  assert.equal(got?.name, "é.epub");
  assert.deepEqual([...new Uint8Array(got!.bytes)], [1, 2, 3]);
});

test("unframe reads an empty answer as cancel", () => {
  assert.equal(unframe(new ArrayBuffer(0)), null);
});

test("unframe rejects a name longer than the answer", () => {
  assert.throws(() => unframe(new Uint8Array([0, 0, 0, 9, 65]).buffer));
});
