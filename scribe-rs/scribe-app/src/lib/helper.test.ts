import test from "node:test";
import assert from "node:assert/strict";
import { describeState, haltView, type HelperConnection } from "./helper.ts";

const base: HelperConnection = { state: "starting", base_url: null, token: null, detail: null };

test("running shows plain Ready status without URL or token", () => {
  const text = describeState({ ...base, state: "running", base_url: "http://127.0.0.1:8137", token: "test-token" });
  assert.equal(text, "Ready");
  assert.ok(!text.includes("127.0.0.1"));
  assert.ok(!text.includes("test-token"));
});

test("halt screens carry the egui titles and the reason, running and starting have none", () => {
  const missing = haltView({ ...base, state: "missing", detail: "no helper found" });
  assert.deepEqual(missing, { title: "No helper connected.", reason: "no helper found" });
  assert.equal(haltView({ ...base, state: "crashed", detail: "died 3 times" })?.title, "Helper crashed.");
  const mismatch = haltView({ ...base, state: "version_mismatch", detail: "helper speaks api 2, app needs 1" });
  assert.equal(mismatch?.title, "Helper speaks a contract this app does not know.");
  assert.match(mismatch?.reason ?? "", /api 2, app needs 1: upgrade one side.*then Retry/);
  assert.equal(haltView({ ...base, state: "running" }), null);
  assert.equal(haltView(base), null);
});

test("failure states show the reason", () => {
  assert.match(describeState({ ...base, state: "missing", detail: "no helper found" }), /no helper found/);
  assert.match(describeState({ ...base, state: "crashed", detail: "died 3 times" }), /died 3 times/);
});
