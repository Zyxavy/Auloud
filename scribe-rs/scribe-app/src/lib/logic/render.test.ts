import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import type { BundleEntry, Job, PlanResult } from "../api/types.ts";
import {
  activeBuildJob,
  chaptersArg,
  deviceLabel,
  emptyForm,
  finishedLines,
  formatAudioTime,
  formatDurationEstimate,
  isChapterReady,
  parsePosition,
  selectionSummary,
  setPages,
  setRange,
  speedLabel,
  summarizePlan,
  toBuildRequest,
  toggle,
  toSelection,
} from "./render.ts";

test("compact audio and including the original are independent", () => {
  for (const compact of [false, true]) {
    for (const omitSource of [false, true]) {
      const form = { ...emptyForm(), compact, omitSource };
      const build = toBuildRequest(form, "auto");
      assert.equal(build.codec ?? "mp3", compact ? "opus" : "mp3");
      assert.equal(toSelection(form, "auto").codec, build.codec);
      assert.equal(build.omit_source ?? false, omitSource);
    }
  }
});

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

test("finished lines name audiobooks in plain language and the next step", () => {
  assert.deepEqual(finishedLines([]), []);
  assert.deepEqual(finishedLines([bundle("b1", 3, true), bundle("b2", 1, false)]), [
    "3 chapters, 1 min, ready",
    "1 chapter, 1 min, check failed",
    "Next: open Send to tablet to transfer the audiobook",
  ]);
  assert.deepEqual(finishedLines([bundle("b9", 2, false)]), [
    "2 chapters, 1 min, check failed",
    "Next: open Check audio to review errors",
  ]);
});

test("recorded plan summarizes into plain language", () => {
  const plan = JSON.parse(readFileSync(new URL("../../../tests/fixtures/plan.json", import.meta.url), "utf8")) as PlanResult;
  assert.deepEqual(plan.selected_chapters, [1]);
  assert.equal(plan.is_range, true);
  assert.equal(plan.to_render_sentences, 25);
  assert.notEqual(plan.message, "");
  assert.deepEqual(summarizePlan(plan), {
    scope: "1 of 2 chapters (1)",
    chapters: "1 chapter to make",
    sentences: "25 sentences to make",
    estimate: "Estimate available after your first audiobook",
    pages: null,
    rangeNote: "Range audiobook: chapters are numbered in order and saved separately from the full book.",
  });
});

test("selectionSummary, deviceLabel, speedLabel, and formatDurationEstimate cover edge cases", () => {
  assert.equal(selectionSummary(emptyForm(), 5), "Whole book (5 chapters)");
  assert.equal(selectionSummary(toggle(emptyForm(), 2), 5), "Custom selection: chapter 2");
  assert.equal(selectionSummary(setRange(emptyForm(), "1-3"), 5), "Custom selection: chapters 1-3");
  assert.equal(selectionSummary(setPages(emptyForm(), "5-6"), 5), "Custom selection: pages 5-6");
  assert.equal(deviceLabel("auto"), "Automatic");
  assert.equal(deviceLabel("cpu"), "CPU");
  assert.equal(deviceLabel("cuda"), "GPU (CUDA)");
  assert.equal(speedLabel("balanced"), "Balanced");
  assert.equal(formatDurationEstimate(null), "Estimate available after your first audiobook");
  assert.equal(formatDurationEstimate(45), "About 45 seconds");
  assert.equal(formatDurationEstimate(125), "About 3 minutes");
  assert.equal(formatDurationEstimate(3720), "About 1h 2m");
});

test("build modes omit default throughput and keep plan selection unchanged", () => {
  const base = toggle(emptyForm(), 2);
  assert.deepEqual(toSelection(base, "auto"), { device: "auto", chapters: "2" });
  assert.deepEqual(toBuildRequest(base, "auto"), { device: "auto", chapters: "2" });

  const listen = { ...base, mode: "listen" as const, positionText: "5" };
  assert.deepEqual(toSelection(listen, "auto"), { device: "auto", chapters: "2" });
  assert.deepEqual(toBuildRequest(listen, "auto"), { device: "auto", chapters: "2", mode: "listen" });

  const contNoPos = { ...base, mode: "continue" as const, positionText: "  " };
  assert.deepEqual(toSelection(contNoPos, "auto"), { device: "auto", chapters: "2" });
  assert.deepEqual(toBuildRequest(contNoPos, "auto"), { device: "auto", chapters: "2", mode: "continue" });

  const contWithPos = { ...base, mode: "continue" as const, positionText: "4" };
  assert.deepEqual(toSelection(contWithPos, "auto"), { device: "auto", chapters: "2" });
  assert.deepEqual(toBuildRequest(contWithPos, "auto"), { device: "auto", chapters: "2", mode: "continue", position: 4 });
});

test("parsePosition accepts blank and positive integers only", () => {
  assert.deepEqual(parsePosition(""), { ok: true, value: undefined });
  assert.deepEqual(parsePosition("   "), { ok: true, value: undefined });
  assert.deepEqual(parsePosition("1"), { ok: true, value: 1 });
  assert.deepEqual(parsePosition(" 12 "), { ok: true, value: 12 });
  assert.equal(parsePosition("0").ok, false);
  assert.equal(parsePosition("-2").ok, false);
  assert.equal(parsePosition("1.5").ok, false);
  assert.equal(parsePosition("abc").ok, false);
});

test("activeBuildJob picks newest non-terminal build job for the book", () => {
  const mkJob = (id: string, book_id: string, kind: Job["kind"], state: Job["state"]): Job => ({
    id,
    book_id,
    kind,
    state,
    created: "2026-10-11T13:45:25Z",
    updated: "2026-10-11T13:45:25Z",
    pid: null,
    exit: null,
    summary: { cached: 0, rendered: 0, audio_ms: 0, wall_s: 0 },
    error: null,
    chapters: null,
    pages: null,
    device: "auto",
    source_file: null,
    voices: null,
    engine: null,
    engine_version: null,
    text_hash: null,
    bundle: null,
    destination: null,
    dest_bundle: null,
    bundle_id: null,
    bytes_total: null,
    bytes_copied: null,
    verification: null,
  });

  const jobs = [
    mkJob("j-cancelled", "b1", "build", "cancelled"),
    mkJob("j-draft", "b1", "draft", "running"),
    mkJob("j-other", "b2", "build", "running"),
    mkJob("j-paused", "b1", "build", "paused"),
    mkJob("j-older", "b1", "build", "running"),
  ];
  assert.equal(activeBuildJob(jobs, "b1")?.id, "j-paused");
  assert.equal(activeBuildJob([mkJob("j-int", "b1", "build", "interrupted")], "b1")?.id, "j-int");
  assert.equal(activeBuildJob([mkJob("j-done", "b1", "build", "done")], "b1"), null);
  assert.equal(activeBuildJob([mkJob("j-fail", "b1", "build", "failed")], "b1"), null);
});

test("isChapterReady and formatAudioTime handle edge cases", () => {
  const list = [
    { chapter: 2, state: "ready" as const },
    { chapter: 3, state: "rendering" as const },
    { chapter: 4, state: "failed" as const },
  ];
  assert.equal(isChapterReady(list, 2), true);
  assert.equal(isChapterReady(list, 3), false);
  assert.equal(isChapterReady(list, 4), false);
  assert.equal(isChapterReady(list, 99), false);

  assert.equal(formatAudioTime(0), "0:00");
  assert.equal(formatAudioTime(-5), "0:00");
  assert.equal(formatAudioTime(Number.NaN), "0:00");
  assert.equal(formatAudioTime(5.9), "0:05");
  assert.equal(formatAudioTime(65.2), "1:05");
});
