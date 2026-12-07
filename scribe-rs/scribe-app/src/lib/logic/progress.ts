// Jobs tray math ported from scribe-ui/src/progress.rs: pure predicates and formatting over the
// reported job shape. No totals and no estimates (the jobs list carries none); counts, RTF and cache hits only.
import type { Job, JobSummary } from "../api/types.ts";

/** Terminal states stay visible under history; everything else is live. Unknown states count as live. */
export const isTerminal = (state: string): boolean => ["done", "failed", "cancelled"].includes(state);

/** Pause is graceful at a sentence boundary; only a running job takes it. */
export const canPause = (state: string): boolean => state === "running";

/** Resume reuses cache; the helper owns which resumable states restart. */
export const canResume = (state: string): boolean => ["paused", "interrupted", "failed", "cancelled"].includes(state);

/** Cancel takes queued, paused and running; the server rejects the rest with 409. */
export const canCancel = (state: string): boolean => ["queued", "running", "paused"].includes(state);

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

/** Tray label: kind plus chapter range when the job carries one. */
export const jobLabel = (job: Job): string => {
  if (job.kind === "gpu-setup") return "GPU setup";
  return job.chapters ? `${job.kind} ch ${job.chapters}` : job.kind;
};

/** Quit-intercept decision: cancel only a fresh request with live jobs and no open panel (else the user is trapped). */
export const shouldCancelClose = (closeRequested: boolean, hasLiveJobs: boolean, panelOpen: boolean): boolean =>
  closeRequested && hasLiveJobs && !panelOpen;
