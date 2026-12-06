// Audition clips: fetch the WAV with the token, play it from a Blob URL (an <audio src> cannot send the header).
import { ApiError, authedFetch, parseError, post } from "./api/client.ts";
import type { SampleResult } from "./api/types.ts";

export type Clip = { kind: "clip"; blob: Blob } | { kind: "queued"; jobId: string };

async function fetchWav(voice: string): Promise<Blob> {
  const res = await authedFetch(`/api/voices/${encodeURIComponent(voice)}.wav`);
  if (!res.ok) throw parseError(res.status, await res.text());
  return res.blob();
}

/** The cached clip, else seed it: a cached seed plays now, a queued one answers with its job id. */
export async function loadClip(voice: string, engine: string): Promise<Clip> {
  try {
    return { kind: "clip", blob: await fetchWav(voice) };
  } catch (err) {
    if (!(err instanceof ApiError) || err.rule !== "sample-missing") throw err;
  }
  const sample = await post<SampleResult>(`/api/voices/${encodeURIComponent(voice)}/sample`, { engine });
  if (sample.cached) return { kind: "clip", blob: await fetchWav(voice) };
  return { kind: "queued", jobId: sample.job_id ?? "" };
}

/** Play a blob; `stop()` ends it early. The URL is revoked once playback ends, fails or is stopped; `onEnd(true)` means it failed. */
export function playBlob(blob: Blob, onEnd: (failed: boolean) => void): { stop: () => void; started: Promise<void> } {
  const url = URL.createObjectURL(blob);
  const audio = new Audio(url);
  let done = false;
  const finish = (failed: boolean) => {
    if (done) return;
    done = true;
    audio.pause();
    URL.revokeObjectURL(url);
    onEnd(failed);
  };
  audio.onended = () => finish(false);
  audio.onerror = () => finish(true);
  const started = audio.play().catch((err) => {
    // Stop before play() settles aborts it: that is the user, not a failure.
    if (done || (err instanceof DOMException && err.name === "AbortError")) return finish(false);
    finish(true);
    throw err;
  });
  return { stop: () => finish(false), started };
}
