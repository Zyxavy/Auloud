import type {
  NarrationMatchCount,
  NarrationMatchesRequest,
  NarrationPreviewRequest,
  NarrationProfile,
  NarrationRule,
  NarrationSelectionScope,
} from "../api/types.ts";
import { chaptersArg, type Form } from "./render.ts";

export interface NarrationDraft {
  profile: NarrationProfile;
  rules: NarrationRule[];
}

export const NARRATION_PROFILES: readonly { value: NarrationProfile; label: string }[] = [
  { value: "default", label: "Default" },
  { value: "natural", label: "Natural" },
  { value: "dramatic", label: "Dramatic" },
  { value: "fast", label: "Fast Listening" },
];

export function cloneDraft(source: NarrationDraft): NarrationDraft {
  return {
    profile: source.profile,
    rules: source.rules.map((rule) => ({ match: rule.match, say: rule.say })),
  };
}

export function isNarrationDirty(draft: NarrationDraft, saved: NarrationDraft | null): boolean {
  if (!saved) return false;
  if (draft.profile !== saved.profile || draft.rules.length !== saved.rules.length) return true;
  return draft.rules.some((rule, i) => rule.match !== saved.rules[i].match || rule.say !== saved.rules[i].say);
}

/** Chapters or pages from the Make audio form; pages win over chapters. */
export function toSelectionScope(form: Form): NarrationSelectionScope {
  const pages = form.pagesText.trim();
  if (pages !== "") return { pages };
  const chapters = chaptersArg(form);
  return chapters !== null ? { chapters } : {};
}

export function toMatchesRequest(draft: NarrationDraft, scope: NarrationSelectionScope): NarrationMatchesRequest {
  const body: NarrationMatchesRequest = { profile: draft.profile, rules: draft.rules };
  if (scope.pages !== undefined) body.pages = scope.pages;
  else if (scope.chapters !== undefined) body.chapters = scope.chapters;
  return body;
}

export interface PreviewArgs {
  chapter?: number;
  sid?: number;
  count: number;
}

export type PreviewArgsParse = { ok: true; value: PreviewArgs } | { ok: false; error: string };

function parsePositiveInt(text: string): number | null {
  const trimmed = text.trim();
  if (!/^[1-9]\d*$/.test(trimmed)) return null;
  const value = Number(trimmed);
  return Number.isSafeInteger(value) && value >= 1 ? value : null;
}

export function parsePreviewArgs(chapterText: string, sidText: string, countText: string): PreviewArgsParse {
  let chapter: number | undefined;
  if (chapterText.trim() !== "") {
    const parsed = parsePositiveInt(chapterText);
    if (parsed === null) return { ok: false, error: "Preview chapter must be a positive whole number." };
    chapter = parsed;
  }

  let sid: number | undefined;
  if (sidText.trim() !== "") {
    const parsed = parsePositiveInt(sidText);
    if (parsed === null) return { ok: false, error: "Start sentence must be a positive whole number." };
    sid = parsed;
  }

  let count = 4;
  if (countText.trim() !== "") {
    const parsed = parsePositiveInt(countText);
    if (parsed === null || parsed > 8) return { ok: false, error: "Sentences must be a whole number from 1 to 8." };
    count = parsed;
  }

  const value: PreviewArgs = { count };
  if (chapter !== undefined) value.chapter = chapter;
  if (sid !== undefined) value.sid = sid;
  return { ok: true, value };
}

export function toPreviewRequest(
  draft: NarrationDraft,
  scope: NarrationSelectionScope,
  args: PreviewArgs,
): NarrationPreviewRequest {
  const body: NarrationPreviewRequest = { ...toMatchesRequest(draft, scope), count: args.count };
  if (args.chapter !== undefined) body.chapter = args.chapter;
  if (args.sid !== undefined) body.sid = args.sid;
  return body;
}

export function formatMatchCount(count: NarrationMatchCount): string {
  const base = `${count.inside} in selection, ${count.outside} outside`;
  return count.other_chapters.length > 0 ? `${base} (chapters ${count.other_chapters.join(", ")})` : base;
}
