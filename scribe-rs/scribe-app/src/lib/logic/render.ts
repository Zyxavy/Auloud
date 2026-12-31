// Port of scribe-ui render.rs: which chapters or pages a build covers. One form
// wins at a time: checking a box clears both text fields, typing in either field
// clears the boxes and the other field (the server rejects chapters plus pages).
import type { BuildMode, BuildRequest, BundleEntry, Job, JobChapterStatus, PlanResult } from "../api/types.ts";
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

/** Plain label for device values while keeping wire codes unchanged. */
export function deviceLabel(device: string): string {
  switch (device) {
    case "auto":
      return "Automatic";
    case "cpu":
      return "CPU";
    case "cuda":
      return "GPU (CUDA)";
    default:
      return device;
  }
}

/** Plain label for speed presets. */
export function speedLabel(speed: string): string {
  switch (speed) {
    case "slow":
      return "Slow";
    case "balanced":
      return "Balanced";
    case "fast":
      return "Fast";
    default:
      return speed;
  }
}

/** Plain summary of the active selection before preflight runs. */
export function selectionSummary(form: Form, totalChapters: number): string {
  const pages = form.pagesText.trim();
  if (pages !== "") return `Custom selection: pages ${pages}`;
  const range = form.rangeText.trim();
  if (range !== "") return `Custom selection: chapters ${range}`;
  if (form.picked.length > 0) {
    const label = form.picked.length === 1 ? "chapter" : "chapters";
    return `Custom selection: ${label} ${form.picked.join(", ")}`;
  }
  return `Whole book (${totalChapters} ${totalChapters === 1 ? "chapter" : "chapters"})`;
}

/** Readable duration estimate from preflight seconds. */
export function formatDurationEstimate(seconds: number | null): string {
  if (seconds === null || !Number.isFinite(seconds) || seconds <= 0) {
    return "Estimate available after your first audiobook";
  }
  const rounded = Math.ceil(seconds);
  if (rounded < 60) return `About ${rounded} ${rounded === 1 ? "second" : "seconds"}`;
  const minutes = Math.ceil(rounded / 60);
  if (minutes < 60) return `About ${minutes} ${minutes === 1 ? "minute" : "minutes"}`;
  const hours = Math.floor(minutes / 60);
  const rem = minutes % 60;
  return rem === 0 ? `About ${hours}h` : `About ${hours}h ${rem}m`;
}

function formatChapterList(chapters: number[]): string {
  if (chapters.length <= 6) return chapters.join(", ");
  return `${chapters.slice(0, 5).join(", ")} and ${chapters.length - 5} more`;
}

export interface PlanSummary {
  scope: string;
  chapters: string;
  sentences: string;
  estimate: string;
  pages: string | null;
  rangeNote: string | null;
}

/** Structured plain-language preflight summary replacing raw CLI `<pre>` output. */
export function summarizePlan(plan: PlanResult): PlanSummary {
  const totalUnit = plan.source_chapters_total === 1 ? "chapter" : "chapters";
  const scope = !plan.is_range && plan.selected_chapters.length === plan.source_chapters_total
    ? `Whole book (${plan.source_chapters_total} ${totalUnit})`
    : `${plan.selected_chapters.length} of ${plan.source_chapters_total} ${totalUnit} (${formatChapterList(plan.selected_chapters)})`;

  let chapters: string;
  if (plan.to_render_chapters === 0) {
    chapters = `All ${plan.cached_chapters} ${plan.cached_chapters === 1 ? "chapter" : "chapters"} already saved`;
  } else if (plan.cached_chapters === 0) {
    chapters = `${plan.to_render_chapters} ${plan.to_render_chapters === 1 ? "chapter" : "chapters"} to make`;
  } else {
    chapters = `${plan.to_render_chapters} to make, ${plan.cached_chapters} already saved`;
  }

  let sentences: string;
  if (plan.to_render_sentences === 0) {
    sentences = `All ${plan.cached_sentences} sentences already saved`;
  } else if (plan.cached_sentences === 0) {
    sentences = `${plan.to_render_sentences} ${plan.to_render_sentences === 1 ? "sentence" : "sentences"} to make`;
  } else {
    sentences = `${plan.to_render_sentences} to make, ${plan.cached_sentences} already saved`;
  }

  return {
    scope,
    chapters,
    sentences,
    estimate: formatDurationEstimate(plan.estimated_seconds),
    pages: plan.page_resolution ? plan.page_resolution : null,
    rangeNote: plan.is_range
      ? "Range audiobook: chapters are numbered in order and saved separately from the full book."
      : null,
  };
}

/** One plain-language line per finished audiobook plus the next step; empty when there are none. */
export function finishedLines(bundles: BundleEntry[]): string[] {
  if (bundles.length === 0) return [];
  const lines = bundles.map((b) => {
    const status = b.validation_status === "needs_revalidation" ? "needs checking" : b.valid ? "ready" : "check failed";
    const span = b.source_start != null && b.source_end != null
      ? `Chapters ${b.source_start} to ${b.source_end}`
      : `${b.chapters} ${b.chapters === 1 ? "chapter" : "chapters"}`;
    const mins = b.duration_ms > 0 ? `, ${Math.max(1, Math.ceil(b.duration_ms / 60000))} min` : "";
    return `${span}${mins}, ${status}`;
  });
  if (bundles.some((b) => b.validation_status === "needs_revalidation")) lines.push("Next: select Check audio to verify the audiobook");
  else lines.push(bundles.some((b) => b.valid) ? "Next: open Send to tablet to transfer the audiobook" : "Next: open Check audio to review errors");
  return lines;
}
