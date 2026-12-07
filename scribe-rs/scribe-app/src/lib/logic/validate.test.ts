import assert from "node:assert/strict";
import { test } from "node:test";
import type { BundleEntry, ErrorBody, ValidateResult } from "../api/types.ts";
import { lines } from "./validate.ts";

const finding = (file: string, rule: string, message: string): ErrorBody => ({ file, rule, message });
const bundle = (id: string, valid: boolean, errors: ErrorBody[]): BundleEntry => ({ id, path: `bundles/${id}`, chapters: 1, duration_ms: 1000, valid, errors });
const result = (valid: boolean, validation: ErrorBody[], bundles: BundleEntry[]): ValidateResult => ({ book_id: "b", valid, validation, bundles });

test("valid bundle ticks and confirms", () => {
  assert.deepEqual(lines(result(true, [], [bundle("b1", true, [])])), ["b1: valid", "book validates"]);
});

test("invalid bundle names every finding", () => {
  assert.deepEqual(
    lines(result(false, [finding("manifest.json", "bad-shape", "no id")], [bundle("b1", false, [finding("audio/ch001.mp3", "missing-audio", "gone")])])),
    ["b1: invalid", "audio/ch001.mp3: missing-audio: gone", "manifest.json: bad-shape: no id"],
  );
});
