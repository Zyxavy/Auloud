// Port of scribe-ui render.rs: which chapters or pages a build covers. One form
// wins at a time: checking a box clears both text fields, typing in either field
// clears the boxes and the other field (the server rejects chapters plus pages).
import type { BuildMode, BuildRequest, BundleEntry, Job, JobChapterStatus } from "../api/types.ts";
import { isTerminal } from "./progress.ts";

export const SPEEDS = ["slow", "balanced", "fast"] as const;

export const BUILD_MODES: readonly { value: BuildMode; label: string }[] = [
  { value: "throughput", label: "Maximum throughput" },
  { value: "listen", label: "Listen now" },
  { value: "continue", label: "Continue reading" },
];

export interface Form {
  compact: boolean;
  omitSource: boolean;
  /** Checked chapter indexes, sorted. */
  picked: number[];
  rangeText: string;
  pagesText: string;
  /** Device override; null means the app setting. */
  deviceOverride: string | null;
  /** Render speed override; null means the helper default (balanced). */
  speedOverride: BuildRequest["render_speed"] | null;
  /** Build scheduling mode; throughput is the default and omitted on build POST. */
  mode: BuildMode;
  /** Optional positive source chapter for continue mode. */
  positionText: string;
}

export const emptyForm = (): Form => ({
  compact: false,
  omitSource: false,
  picked: [],
  rangeText: "",
  pagesText: "",
  deviceOverride: null,
  speedOverride: null,
  mode: "throughput",
  positionText: "",
});

/** Check or uncheck one chapter box (boxes win: both texts clear). */
export function toggle(form: Form, index: number): Form {
  const picked = form.picked.includes(index) ? form.picked.filter((i) => i !== index) : [...form.picked, index].sort((a, b) => a - b);
  return { ...form, picked, rangeText: "", pagesText: "" };
}

/** Edit the chapter range field (range wins: boxes and pages clear). */
export const setRange = (form: Form, text: string): Form => ({ ...form, rangeText: text, picked: [], pagesText: "" });

/** Edit the PDF page range field (pages win: boxes and range clear). */
export const setPages = (form: Form, text: string): Form => ({ ...form, pagesText: text, picked: [], rangeText: "" });

/** Range text when set, else the picked boxes joined ("1,3,4"); null renders the whole book. */
export function chaptersArg(form: Form): string | null {
  const range = form.rangeText.trim();
  if (range !== "") return range;
  return form.picked.length === 0 ? null : form.picked.join(",");
}

/** Plan body: pages win over chapters; the device is always sent (app setting as fallback). */
export function toSelection(form: Form, appDevice: string): BuildRequest {
  const pages = form.pagesText.trim();
  const chapters = pages === "" ? chaptersArg(form) : null;
  const body: BuildRequest = { device: form.deviceOverride ?? appDevice };
  if (form.compact) body.codec = "opus";
  if (chapters !== null) body.chapters = chapters;
  if (pages !== "") body.pages = pages;
  if (form.speedOverride) body.render_speed = form.speedOverride;
  return body;
}

export type PositionParse = { ok: true; value: number | undefined } | { ok: false; error: string };

/** Parse the optional continue-reading starting chapter (blank means omit; otherwise positive integer). */
export function parsePosition(text: string): PositionParse {
  const trimmed = text.trim();
  if (trimmed === "") return { ok: true, value: undefined };
  if (!/^[1-9]\d*$/.test(trimmed)) {
    return { ok: false, error: "Continue chapter must be a positive whole number." };
  }
  const value = Number(trimmed);
  if (!Number.isSafeInteger(value) || value < 1) {
    return { ok: false, error: "Continue chapter must be a positive whole number." };
  }
  return { ok: true, value };
}

/** Build body: selection plus non-default mode and optional continue position. */
export function toBuildRequest(form: Form, appDevice: string): BuildRequest {
  const body = toSelection(form, appDevice);
  if (form.omitSource) body.omit_source = true;
  if (form.mode !== "throughput") body.mode = form.mode;
  if (form.mode === "continue") {
    const parsed = parsePosition(form.positionText);
    if (parsed.ok && parsed.value !== undefined) body.position = parsed.value;
  }
  return body;
}

/** Newest live build job for this book (queued, running, paused, or interrupted). */
export function activeBuildJob(jobs: Job[], bookId: string): Job | null {
  return jobs.find((job) => job.kind === "build" && job.book_id === bookId && !isTerminal(job.state)) ?? null;
}

/** True while a source chapter is still reported ready in the current job's chapter list. */
export function isChapterReady(chapters: JobChapterStatus[], chapter: number): boolean {
  return chapters.some((entry) => entry.chapter === chapter && entry.state === "ready");
}

/** Format seconds as M:SS for the chapter audio scrubber. */
export function formatAudioTime(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds <= 0) return "0:00";
  const whole = Math.floor(seconds);
  return `${Math.floor(whole / 60)}:${String(whole % 60).padStart(2, "0")}`;
}

/** One line per finished bundle plus the next step; empty when there are no bundles. */
export function finishedLines(bundles: BundleEntry[]): string[] {
  if (bundles.length === 0) return [];
  const lines = bundles.map((b) => {
    const status = b.validation_status === "needs_revalidation" ? "unverified" : b.valid ? "valid" : "invalid";
    return `${b.id}: ${b.chapters} chapters, ${status} (${b.path})`;
  });
  if (bundles.some((b) => b.validation_status === "needs_revalidation")) lines.push("Next: select Check audio to verify the audiobook");
  else lines.push(bundles.some((b) => b.valid) ? "Next: send the audiobook to the tablet" : "Next: fix the errors and make audio again");
  return lines;
}
