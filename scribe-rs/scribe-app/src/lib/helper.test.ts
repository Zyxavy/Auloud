import test from "node:test";
import assert from "node:assert/strict";
import { describeState, type HelperConnection } from "./helper.ts";

const base: HelperConnection = { state: "starting", base_url: null, token: null, detail: null };

test("running shows the address and never the token", () => {
  const text = describeState({ ...base, state: "running", base_url: "http://127.0.0.1:8137", token: "test-token" });
  assert.equal(text, "Helper running at http://127.0.0.1:8137");
  assert.ok(!text.includes("test-token"));
});

test("failure states show the reason", () => {
  assert.match(describeState({ ...base, state: "missing", detail: "no helper found" }), /no helper found/);
  assert.match(describeState({ ...base, state: "crashed", detail: "died 3 times" }), /died 3 times/);
});
