// Jobs tray math ported from scribe-ui/src/progress.rs: pure predicates and formatting over the
// reported job shape. No totals and no estimates (the jobs list carries none); counts, RTF and cache hits only.
import type { Job, JobKind, JobState, JobSummary } from "../api/types.ts";

/** Terminal states stay visible under history; everything else is live. Unknown states count as live. */
export const isTerminal = (state: string): boolean => ["done", "failed", "cancelled"].includes(state);

const controls: Record<JobKind, { pause: boolean; resume: boolean }> = {
  build: { pause: true, resume: true },
  draft: { pause: true, resume: true },
  transfer: { pause: false, resume: true },
  "voices-sample": { pause: false, resume: true },
  "gpu-setup": { pause: false, resume: false },
};

export function jobControls(kind: JobKind, state: JobState) {
  return {
    pause: controls[kind]?.pause && state === "running",
    resume: controls[kind]?.resume && ["paused", "interrupted", "failed", "cancelled"].includes(state),
    cancel: ["queued", "running", "paused"].includes(state),
  };
}

/** Sentences done this job (rendered plus cache hits). */
export const doneSentences = (summary: JobSummary): number => summary.rendered + summary.cached;

/** Real-time factor from reported counters (null until both move). */
export function rtf(summary: JobSummary): number | null {
  return summary.audio_ms > 0 && summary.wall_s > 0 && Number.isFinite(summary.wall_s)
    ? summary.audio_ms / 1000 / summary.wall_s
    : null;
}

/** One decimal plus the unit (`2.4x`). */
export const formatRtf = (value: number): string => `${value.toFixed(1)}x`;

/** Wall clock as `45s` or `3m 12s`. */
export function formatWall(wallS: number): string {
  if (!Number.isFinite(wallS) || wallS < 0) return "0s";
  const total = Math.floor(wallS);
  return total < 60 ? `${total}s` : `${Math.floor(total / 60)}m ${String(total % 60).padStart(2, "0")}s`;
}

/** Split the newest-first server list into live rows and settled history (order preserved). */
export function splitJobs(jobs: Job[]): { live: Job[]; history: Job[] } {
  const settled = (job: Job) => isTerminal(job.state) || job.kind === "gpu-setup" && job.state === "interrupted";
  return { live: jobs.filter((j) => !settled(j)), history: jobs.filter(settled) };
}

/** Plain-language tray label: activity plus chapter range when the job carries one. */
export const jobLabel = (job: Job): string => {
  switch (job.kind) {
    case "gpu-setup":
      return "GPU setup";
    case "build":
      return job.chapters ? `Make audio (chapters ${job.chapters})` : "Make audio";
    case "draft":
      return "Draft";
    case "voices-sample":
      return "Voice sample";
    case "transfer":
      return "Copy audiobook";
    default:
      return job.chapters ? `${job.kind} (chapters ${job.chapters})` : job.kind;
  }
};

/** Plain-language chip label for a job state. */
export const jobStateLabel = (state: string): string => {
  switch (state) {
    case "queued":
      return "Queued";
    case "running":
      return "Running";
    case "paused":
      return "Paused";
    case "done":
      return "Done";
    case "failed":
      return "Failed";
    case "cancelled":
      return "Cancelled";
    case "interrupted":
      return "Interrupted";
    default:
      return state;
  }
};
