import assert from "node:assert/strict";
import { test } from "node:test";
import type { CastStat } from "../api/types.ts";
import { formatQuoteLocation, formatSpeakerName, formatSpeakerRole, mergeVoiceOptions, pageWindow, parseSpeed, speakerOptions } from "./cast.ts";

const stat = (character: string, kind: CastStat["kind"]): CastStat => ({ character, kind, voice: "v", speed: 1, lines: 0, minutes: 0, low: 0 });

test("currents come first without duplicates", () => {
  assert.deepEqual(mergeVoiceOptions(["am_adam", "jf_alpha"], ["jf_alpha", "af_bella", ""]), ["am_adam", "jf_alpha", "af_bella"]);
});

test("empty lists stay empty", () => {
  assert.deepEqual(mergeVoiceOptions([], []), []);
});

test("speeds take positive finite only", () => {
  assert.deepEqual(parseSpeed("1.1"), { ok: true, value: 1.1 });
  assert.deepEqual(parseSpeed(" 2 "), { ok: true, value: 2 });
  for (const bad of ["0", "-1", "fast", "", "1e999", "0x10", "NaN"]) assert.equal(parseSpeed(bad).ok, false, bad);
  assert.deepEqual(parseSpeed("fast"), { ok: false, error: 'speed must be a number above 0 (got "fast")' });
});

test("speaker options skip generics", () => {
  const stats = [stat("narrator", "narrator"), stat("Alice", "character"), stat("default_female", "generic")];
  assert.deepEqual(speakerOptions(stats), ["narrator", "Alice"]);
});

test("page window labels", () => {
  assert.equal(pageWindow(384, 1, 100), "1-100 of 384");
  assert.equal(pageWindow(384, 4, 100), "301-384 of 384");
  assert.equal(pageWindow(384, 9, 100), "0 of 384");
  assert.equal(pageWindow(0, 1, 100), "0 of 0");
});

test("formats speaker names, roles, and quote locations in plain language", () => {
  assert.equal(formatSpeakerName("narrator"), "Narrator");
  assert.equal(formatSpeakerName("default_female"), "Default female");
  assert.equal(formatSpeakerName("default_male"), "Default male");
  assert.equal(formatSpeakerName("Alice"), "Alice");
  assert.equal(formatSpeakerRole("narrator"), null);
  assert.equal(formatSpeakerRole("character"), null);
  assert.equal(formatSpeakerRole("generic"), "Fallback voice");
  assert.equal(formatQuoteLocation({ chapter: 1, block: 8, quote: 1 }), "Chapter 1, paragraph 8, quote 1");
});
