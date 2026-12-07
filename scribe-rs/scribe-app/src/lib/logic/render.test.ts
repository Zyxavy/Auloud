import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import type { PlanResult } from "../api/types.ts";
import type { BundleEntry } from "../api/types.ts";
import { chaptersArg, emptyForm, finishedLines, setPages, setRange, toggle, toSelection } from "./render.ts";

test("boxes join sorted and clear texts", () => {
  let form = { ...emptyForm(), rangeText: "2-3", pagesText: "5-6" };
  form = toggle(toggle(form, 4), 1);
  assert.equal(chaptersArg(form), "1,4");
  assert.equal(form.rangeText, "");
  assert.equal(form.pagesText, "");
  assert.equal(chaptersArg(toggle(form, 4)), "1");
});

test("range wins over boxes and pages", () => {
  const form = setRange(toggle(emptyForm(), 1), "2-3");
  assert.deepEqual(form.picked, []);
  assert.equal(form.pagesText, "");
  assert.equal(chaptersArg(form), "2-3");
  const sel = toSelection(form, "auto");
  assert.equal(sel.chapters, "2-3");
  assert.equal(sel.pages, undefined);
});

test("pages win over everything", () => {
  const form = setPages(setRange(toggle(emptyForm(), 1), "2-3"), "5-6");
  assert.deepEqual(form.picked, []);
  assert.equal(form.rangeText, "");
  const sel = toSelection(form, "cpu");
  assert.equal(sel.pages, "5-6");
  assert.equal(sel.chapters, undefined);
  assert.equal(sel.device, "cpu");
});

test("empty form renders the whole book on the app device", () => {
  assert.deepEqual(toSelection(emptyForm(), "auto"), { device: "auto" });
});

test("device override beats the app setting and clears", () => {
  assert.equal(toSelection({ ...emptyForm(), deviceOverride: "cuda" }, "auto").device, "cuda");
  assert.equal(toSelection({ ...emptyForm(), deviceOverride: null }, "auto").device, "auto");
});

test("speed override serializes only when set", () => {
  assert.ok(!JSON.stringify(toSelection(emptyForm(), "auto")).includes("render_speed"));
  assert.ok(JSON.stringify(toSelection({ ...emptyForm(), speedOverride: "fast" }, "auto")).includes('"render_speed":"fast"'));
});

const bundle = (id: string, chapters: number, valid: boolean): BundleEntry => ({ id, path: `bundles/${id}`, chapters, duration_ms: 1000, valid, errors: [] });

test("finished lines name bundles and the next step", () => {
  assert.deepEqual(finishedLines([]), []);
  assert.deepEqual(finishedLines([bundle("b1", 3, true), bundle("b2", 1, false)]), [
    "b1: 3 chapters, valid (bundles/b1)",
    "b2: 1 chapters, invalid (bundles/b2)",
    "Next: send the audiobook to the tablet",
  ]);
  assert.deepEqual(finishedLines([bundle("b9", 2, false)]), ["b9: 2 chapters, invalid (bundles/b9)", "Next: fix the errors and make audio again"]);
});

test("recorded plan pins the preflight shape", () => {
  const plan = JSON.parse(readFileSync(new URL("../../../tests/fixtures/plan.json", import.meta.url), "utf8")) as PlanResult;
  assert.deepEqual(plan.selected_chapters, [1]);
  assert.equal(plan.is_range, true);
  assert.equal(plan.to_render_sentences, 25);
  assert.notEqual(plan.message, "");
});
