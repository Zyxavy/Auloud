// Cast table helpers (port of scribe-ui cast.rs). Voice assignments and speeds
// round-trip through PATCH ops; what the numbers mean stays in Python.
import type { CastStat } from "../api/types.ts";

/** Audition engine (the helper's default; the voice dropdown lists its voices). */
export const AUDITION_ENGINE = "kokoro";

/** Dropdown options: voices the cast already uses first, then the listed ones. Order kept, duplicates dropped. */
export function mergeVoiceOptions(currents: string[], listed: string[]): string[] {
  const options: string[] = [];
  for (const voice of [...currents, ...listed]) {
    if (voice !== "" && !options.includes(voice)) options.push(voice);
  }
  return options;
}

/** Picker window label (`1-100 of 384`; past-the-end says `0 of N`). Port of cast.rs page_window. */
export function pageWindow(total: number, page: number, perPage: number): string {
  if (total === 0 || perPage === 0) return "0 of 0";
  const first = (Math.max(page, 1) - 1) * perPage + 1;
  if (first > total) return `0 of ${total}`;
  return `${first}-${Math.min(page * perPage, total)} of ${total}`;
}

const NUMBER = /^[+-]?(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?$/;

/** Parse a speed field: a finite number above 0 (the server rejects the rest with bad-op). */
export function parseSpeed(text: string): { ok: true; value: number } | { ok: false; error: string } {
  const value = NUMBER.test(text.trim()) ? Number(text.trim()) : NaN;
  if (Number.isFinite(value) && value > 0) return { ok: true, value };
  return { ok: false, error: `speed must be a number above 0 (got ${JSON.stringify(text)})` };
}

/**
 * Speakers for the first-person dropdown: narrator plus real characters (generics fail validation server-side).
 * Port of cast.rs speaker_options; TS6's override pickers reuse it.
 */
export function speakerOptions(stats: CastStat[]): string[] {
  const options = ["narrator"];
  for (const stat of stats) {
    if (stat.kind === "character" && !options.includes(stat.character)) options.push(stat.character);
  }
  return options;
}

/** Friendly speaker label for everyday views (keeps raw wire keys out of labels). */
export function formatSpeakerName(speaker: string): string {
  switch (speaker) {
    case "narrator":
      return "Narrator";
    case "default_female":
      return "Default female";
    case "default_male":
      return "Default male";
    default:
      return speaker;
  }
}

/** Optional plain role hint for cast rows. */
export function formatSpeakerRole(kind: CastStat["kind"]): string | null {
  return kind === "generic" ? "Fallback voice" : null;
}

/** Plain-language quote position replacing raw "1.8.1" tuples. */
export function formatQuoteLocation(q: { chapter: number; block: number; quote: number }): string {
  return `Chapter ${q.chapter}, paragraph ${q.block}, quote ${q.quote}`;
}
