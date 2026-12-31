import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import type { Job, JobSummary } from "../api/types.ts";
import {
  jobControls,
  doneSentences,
  formatRtf,
  formatWall,
  isTerminal,
  jobLabel,
  jobStateLabel,
  rtf,
  splitJobs,
} from "./progress.ts";

const job = (id: string, kind: string, state: string, over: Partial<Job> = {}): Job =>
  ({ id, book_id: "book-1", kind, state, summary: { cached: 0, rendered: 0, audio_ms: 0, wall_s: 0 }, chapters: null, ...over }) as Job;
const summary = (over: Partial<JobSummary>): JobSummary => ({ cached: 0, rendered: 0, audio_ms: 0, wall_s: 0, ...over });

test("terminal_states_split_into_history_in_order", () => {
  const jobs = [
    job("a", "build", "running"),
    job("b", "draft", "done"),
    job("c", "build", "paused"),
    job("d", "draft", "failed"),
    job("e", "build", "cancelled"),
    job("f", "draft", "queued"),
    job("g", "build", "interrupted"),
  ];
  const { live, history } = splitJobs(jobs);
  assert.deepEqual(live.map((j) => j.id), ["a", "c", "f", "g"]);
  assert.deepEqual(history.map((j) => j.id), ["b", "d", "e"]);
});

test("unknown_states_stay_visible_as_live", () => {
  assert.equal(isTerminal("migrating"), false);
  const { live, history } = splitJobs([job("a", "build", "migrating")]);
  assert.equal(live.length, 1);
  assert.equal(history.length, 0);
});

test("control_matrix_matches_the_contract", () => {
  for (const kind of ["build", "draft", "transfer", "voices-sample", "gpu-setup"] as const) {
    for (const state of ["queued", "running", "paused", "interrupted", "failed", "cancelled", "done"] as const) {
      assert.deepEqual(jobControls(kind, state), {
        pause: state === "running" && (kind === "build" || kind === "draft"),
        resume: kind !== "gpu-setup" && ["paused", "interrupted", "failed", "cancelled"].includes(state),
        cancel: ["queued", "running", "paused"].includes(state),
      }, kind + " " + state);
    }
  }
});

test("rtf_needs_both_counters_moving", () => {
  const value = rtf(summary({ audio_ms: 110_285, wall_s: 28.87 }));
  assert.ok(value !== null);
  assert.ok(Math.abs(value - 3.82) < 0.05, String(value));
  assert.equal(formatRtf(value).slice(-1), "x");
  assert.equal(rtf(summary({})), null);
  assert.equal(rtf(summary({ audio_ms: 1000, wall_s: 0 })), null);
});

test("counts_add_cache_hits", () => {
  assert.equal(doneSentences(summary({ cached: 12, rendered: 13 })), 25);
});

test("wall_formats_without_decimals", () => {
  assert.equal(formatWall(45), "45s");
  assert.equal(formatWall(192), "3m 12s");
  assert.equal(formatWall(NaN), "0s");
});

test("labels_carry_chapters_when_present", () => {
  const j = job("a", "build", "running");
  assert.equal(jobLabel(j), "Make audio");
  j.chapters = "1-3";
  assert.equal(jobLabel(j), "Make audio (chapters 1-3)");
  assert.equal(jobLabel(job("b", "draft", "running")), "Draft");
  assert.equal(jobLabel(job("c", "transfer", "running")), "Copy audiobook");
  assert.equal(jobStateLabel("running"), "Running");
  assert.equal(jobStateLabel("done"), "Done");
});

test("recorded_build_job_marks_done_with_cache_hits", () => {
  const recorded = JSON.parse(readFileSync(new URL("../../../tests/fixtures/build-job.json", import.meta.url), "utf8")) as Job;
  assert.ok(isTerminal(recorded.state));
  assert.equal(doneSentences(recorded.summary), 25);
  const value = rtf(recorded.summary);
  assert.ok(value !== null && Math.abs(value - 3.82) < 0.05);
  const { live, history } = splitJobs([recorded]);
  assert.equal(live.length, 0);
  assert.equal(history.length, 1);
});
