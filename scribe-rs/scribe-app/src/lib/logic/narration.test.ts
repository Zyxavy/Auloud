import assert from "node:assert/strict";
import { test } from "node:test";
import {
  cloneDraft,
  formatMatchCount,
  isNarrationDirty,
  parsePreviewArgs,
  toMatchesRequest,
  toPreviewRequest,
  toSelectionScope,
} from "./narration.ts";
import { emptyForm, setPages, setRange, toggle } from "./render.ts";

test("toSelectionScope mirrors Make audio selection precedence", () => {
  assert.deepEqual(toSelectionScope(emptyForm()), {});
  assert.deepEqual(toSelectionScope(toggle(toggle(emptyForm(), 3), 1)), { chapters: "1,3" });
  assert.deepEqual(toSelectionScope(setRange(emptyForm(), "2-4")), { chapters: "2-4" });
  assert.deepEqual(toSelectionScope(setPages(setRange(emptyForm(), "2-4"), "10-12")), { pages: "10-12" });
});

test("isNarrationDirty detects profile and rule edits", () => {
  const saved = { profile: "default" as const, rules: [{ match: "Auloud", say: "ah-loud" }] };
  const draft = cloneDraft(saved);
  assert.equal(isNarrationDirty(draft, null), false);
  assert.equal(isNarrationDirty(draft, saved), false);
  assert.equal(isNarrationDirty({ ...draft, profile: "dramatic" }, saved), true);
  assert.equal(isNarrationDirty({ ...draft, rules: [{ match: "Auloud", say: "aw-loud" }] }, saved), true);
  assert.equal(isNarrationDirty({ ...draft, rules: [] }, saved), true);
});

test("parsePreviewArgs validates optional chapter, optional sid, and count 1..8", () => {
  assert.deepEqual(parsePreviewArgs("", "", ""), { ok: true, value: { count: 4 } });
  assert.deepEqual(parsePreviewArgs("", "1", "4"), { ok: true, value: { sid: 1, count: 4 } });
  assert.deepEqual(parsePreviewArgs("3", "5", "8"), { ok: true, value: { chapter: 3, sid: 5, count: 8 } });
  assert.equal(parsePreviewArgs("0", "1", "4").ok, false);
  assert.equal(parsePreviewArgs("abc", "1", "4").ok, false);
  assert.equal(parsePreviewArgs("", "0", "4").ok, false);
  assert.equal(parsePreviewArgs("", "1", "0").ok, false);
  assert.equal(parsePreviewArgs("", "1", "9").ok, false);
});

test("toMatchesRequest and toPreviewRequest carry draft, selection, and optional preview fields", () => {
  const draft = { profile: "natural" as const, rules: [{ match: "Nyra", say: "Nigh-rah" }] };
  assert.deepEqual(toMatchesRequest(draft, { chapters: "2-3" }), {
    profile: "natural",
    rules: [{ match: "Nyra", say: "Nigh-rah" }],
    chapters: "2-3",
  });
  assert.deepEqual(toMatchesRequest(draft, { pages: "5-6" }), {
    profile: "natural",
    rules: [{ match: "Nyra", say: "Nigh-rah" }],
    pages: "5-6",
  });
  assert.deepEqual(toPreviewRequest(draft, { chapters: "2" }, { sid: 1, count: 4 }), {
    profile: "natural",
    rules: [{ match: "Nyra", say: "Nigh-rah" }],
    chapters: "2",
    sid: 1,
    count: 4,
  });
  assert.deepEqual(toPreviewRequest(draft, {}, { chapter: 4, sid: 2, count: 6 }), {
    profile: "natural",
    rules: [{ match: "Nyra", say: "Nigh-rah" }],
    chapter: 4,
    sid: 2,
    count: 6,
  });
});

test("formatMatchCount includes outside chapter numbers when present", () => {
  assert.equal(
    formatMatchCount({ inside: 3, outside: 2, other_chapters: [4, 7] }),
    "3 in selection, 2 outside (chapters 4, 7)",
  );
  assert.equal(
    formatMatchCount({ inside: 1, outside: 0, other_chapters: [] }),
    "1 in selection, 0 outside",
  );
});
