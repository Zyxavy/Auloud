// Pure helpers for Send tablet discovery and Render-to-Send handoff verification.
import type { BookDetail, BundleEntry, Job, ValidateResult } from "../api/types.ts";
import type { DiscoveredTablet } from "../tauri.ts";

export interface TrackedHandoff {
  bookId: string;
  jobId: string;
}

export interface SendHandoffTarget {
  token: number;
  bookId: string;
  bundleId: string;
  bundleRevision: string;
  bundlePath: string;
}

export type JobPollDecision =
  | { kind: "wait" }
  | { kind: "verify"; job: Job; bundleId: string; bundleRevision: string }
  | { kind: "block"; reason: string };

export type VerifyHandoffDecision =
  | { ok: true; bundle: BundleEntry }
  | { ok: false; reason: string };

export function formatTabletEndpoint(tablet: Pick<DiscoveredTablet, "address" | "port">): string {
  const host = tablet.address.trim();
  const formattedHost = host.includes(":") && !host.startsWith("[") ? `[${host}]` : host;
  return `${formattedHost}:${tablet.port}`;
}

export function formatTabletLabel(tablet: DiscoveredTablet): string {
  const endpoint = formatTabletEndpoint(tablet);
  const name = tablet.device_name.trim();
  return name ? `${name} (${endpoint})` : endpoint;
}

/** Validate and deduplicate tablet discovery payloads across the Tauri IPC boundary. */
export function sanitizeDiscoveredTablets(raw: unknown): DiscoveredTablet[] {
  if (!Array.isArray(raw)) return [];
  const seen = new Set<string>();
  const out: DiscoveredTablet[] = [];
  for (const item of raw) {
    if (!item || typeof item !== "object") continue;
    const candidate = item as Record<string, unknown>;
    const address = typeof candidate.address === "string" ? candidate.address.trim() : "";
    const port = typeof candidate.port === "number" ? candidate.port : Number.NaN;
    const deviceName = typeof candidate.device_name === "string" ? candidate.device_name.trim() : "";
    if (!address || !Number.isInteger(port) || port < 1 || port > 65535) continue;
    const entry: DiscoveredTablet = { address, port, device_name: deviceName };
    const key = formatTabletEndpoint(entry);
    if (seen.has(key)) continue;
    seen.add(key);
    out.push(entry);
  }
  return out;
}

function isBundleVerified(bundle: BundleEntry): boolean {
  return (
    bundle.valid === true
    && bundle.validation_status !== "invalid"
    && bundle.validation_status !== "needs_revalidation"
  );
}

/** Keep a handoff tied to the verified export even after a book refresh. */
export function findMatchingBundle(
  bundles: BundleEntry[],
  target: Pick<SendHandoffTarget, "bundleId" | "bundleRevision"> & { bundlePath?: string },
): BundleEntry | null {
  return bundles.find(
    (item) =>
      isBundleVerified(item)
      && item.id === target.bundleId
      && (!target.bundlePath || item.path === target.bundlePath)
      && item.revision === target.bundleRevision,
  ) ?? null;
}

/** Decide whether a tracked queued build job is still running, ready to verify, or blocked. */
export function evaluateTrackedJob(
  tracked: TrackedHandoff,
  jobs: Job[],
  selectedBookId: string | null,
): JobPollDecision {
  if (selectedBookId !== tracked.bookId) {
    return { kind: "block", reason: "Did not open Send to tablet because the active book changed." };
  }

  const job = jobs.find((item) => item.id === tracked.jobId);
  if (!job) return { kind: "wait" };

  if (job.kind !== "build" || job.book_id !== tracked.bookId) {
    return {
      kind: "block",
      reason: "Did not open Send to tablet because the tracked job does not match the active book.",
    };
  }

  if (job.state === "queued" || job.state === "running") {
    return { kind: "wait" };
  }

  if (job.state === "paused") {
    if (job.exit === 3) {
      return {
        kind: "block",
        reason: "Did not open Send to tablet because speech review is required. Review flagged sentences in Make audio, then resume the job.",
      };
    }
    return { kind: "block", reason: "Did not open Send to tablet because the audio job was paused." };
  }

  if (job.state === "cancelled") {
    return { kind: "block", reason: "Did not open Send to tablet because the audio job was cancelled." };
  }

  if (job.state === "interrupted") {
    return { kind: "block", reason: "Did not open Send to tablet because the audio job was interrupted." };
  }

  if (job.state === "failed") {
    const detail = job.error ? ` (${job.error.rule}: ${job.error.message})` : "";
    return { kind: "block", reason: `Did not open Send to tablet because the audio job failed${detail}.` };
  }

  if (job.state === "done") {
    if (job.error) {
      return {
        kind: "block",
        reason: `Did not open Send to tablet because the audio job reported an error (${job.error.rule}: ${job.error.message}).`,
      };
    }
    if (job.exit !== 0) {
      return {
        kind: "block",
        reason: `Did not open Send to tablet because the audio job exited with code ${job.exit}.`,
      };
    }
    const bundleId = typeof job.bundle_id === "string" ? job.bundle_id.trim() : "";
    const bundleRevision = typeof job.bundle_revision === "string" ? job.bundle_revision.trim() : "";
    if (!bundleId || !bundleRevision) {
      return {
        kind: "block",
        reason: "Did not open Send to tablet because the finished job did not report an export ID and revision.",
      };
    }
    return { kind: "verify", job, bundleId, bundleRevision };
  }

  return {
    kind: "block",
    reason: `Did not open Send to tablet because the audio job entered an unexpected state (${job.state}).`,
  };
}

/** Verify validation and fresh book detail before navigating to Send with the exact export preselected. */
export function verifyHandoffExport(params: {
  trackedBookId: string;
  selectedBookId: string | null;
  bundleId: string;
  bundleRevision: string;
  validated: ValidateResult;
  freshDetail: BookDetail;
}): VerifyHandoffDecision {
  if (params.selectedBookId !== params.trackedBookId) {
    return { ok: false, reason: "Did not open Send to tablet because the active book changed." };
  }

  if (params.validated.book_id !== params.trackedBookId || params.freshDetail.id !== params.trackedBookId) {
    return { ok: false, reason: "Did not open Send to tablet because validation returned a different book." };
  }

  if (!Array.isArray(params.freshDetail.speech_review)) {
    return { ok: false, reason: "Could not verify speech review. Check Make audio before sending." };
  }
  if (params.freshDetail.speech_review.length > 0) {
    return {
      ok: false,
      reason: "Did not open Send to tablet because speech review items are still pending. Review flagged sentences first.",
    };
  }

  const byId = params.validated.bundles.filter((item) => item.id === params.bundleId);
  if (byId.length === 0) {
    return { ok: false, reason: "Did not open Send to tablet because the finished export is missing." };
  }

  const byRevision = byId.filter(
    (item) => typeof item.revision === "string" && item.revision === params.bundleRevision,
  );
  if (byRevision.length === 0) {
    return {
      ok: false,
      reason: "Did not open Send to tablet because the export is stale and no longer matches the finished job revision.",
    };
  }

  const validatedMatch = byRevision.find(isBundleVerified);
  if (!validatedMatch || params.validated.valid !== true) {
    return {
      ok: false,
      reason: "Did not open Send to tablet because the finished export failed validation checks.",
    };
  }

  const detailById = params.freshDetail.bundles.filter(
    (item) => item.id === params.bundleId && item.path === validatedMatch.path,
  );
  if (detailById.length === 0) {
    return {
      ok: false,
      reason: "Did not open Send to tablet because the finished export is missing from the refreshed book details.",
    };
  }

  const detailByRevision = detailById.find(
    (item) => typeof item.revision === "string" && item.revision === params.bundleRevision,
  );
  if (!detailByRevision) {
    return {
      ok: false,
      reason: "Did not open Send to tablet because the refreshed book details show a stale export revision.",
    };
  }

  if (!isBundleVerified(detailByRevision)) {
    return {
      ok: false,
      reason: "Did not open Send to tablet because the refreshed book details show the export is invalid.",
    };
  }

  return { ok: true, bundle: detailByRevision };
}
