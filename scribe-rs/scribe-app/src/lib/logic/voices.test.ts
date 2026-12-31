import assert from "node:assert/strict";
import { test } from "node:test";
import { formatVoiceLabel, formatVoiceMeta, voiceDisplayName } from "./voices.ts";

test("formats Kokoro voices from describe_voice details", () => {
  assert.equal(
    formatVoiceLabel("af_bella", { name: "af_bella", locale: "American", gender: "female" }),
    "Bella · American English · Female",
  );
  assert.equal(
    formatVoiceLabel("bf_emma", { name: "bf_emma", locale: "British", gender: "female" }),
    "Emma · British English · Female",
  );
  assert.equal(
    formatVoiceLabel("jf_alpha", { name: "jf_alpha", locale: "Japanese", gender: "female" }),
    "Alpha · Japanese · Female",
  );
  assert.equal(
    formatVoiceLabel("ff_siwis", { name: "ff_siwis", locale: "unknown", gender: "female" }),
    "Siwis · Female",
  );
});

test("falls back to prefix heuristics when catalog details have not loaded", () => {
  assert.equal(formatVoiceLabel("am_onyx"), "Onyx · American English · Male");
  assert.equal(formatVoiceLabel("bm_lewis"), "Lewis · British English · Male");
  assert.equal(voiceDisplayName("af_heart"), "Heart");
  assert.equal(formatVoiceMeta("af_heart"), "American English · Female");
});

test("formats Piper voices and unknown IDs gracefully", () => {
  assert.equal(
    formatVoiceLabel("en_US-ryan-low", { name: "en_US-ryan-low", locale: "en-US", gender: "unknown" }),
    "Ryan · en-US · Low",
  );
  assert.equal(
    formatVoiceLabel("piper_demo", { name: "piper_demo", locale: "en_US", gender: "female" }),
    "piper_demo · en-US · Female",
  );
  assert.equal(formatVoiceLabel("custom-voice-1"), "custom-voice-1");
  assert.equal(formatVoiceMeta("custom-voice-1"), "");
});
