# V4 Casting: measure the attribution rules, then improve them

Status: approved plan (owner, 2026-11-30), not started. Decision: D-226. It touches only Python and data, so it is independent of the Tauri and installer plans and can run in parallel with them. Run with `/tiered-build docs/plans/V4-Casting.md`.

**Goal:** know how accurate speaker attribution is today on two public-domain books, then raise it rule by rule, with an automatic gate that rejects any change that makes things worse.

**Why (read before any task):** five ordered rules already exist in `scribe/text/attribution.py` (explicit, pronoun with gender hints, alternation, continuation, fallback; `ATTRIBUTION_RULES_VERSION = 3`), with an eval script (`scribe/dev/eval_speakers.py`) and a 107-line Crime and Punishment gold set (`spec/fixtures/speakers-gold/crime-and-punishment-2ch.yaml`). A real measurement is missing. The EPUB that gold was anchored to is gone, and one book can hide overfitting. Guessing new rules without numbers wastes work. The gate keeps high-confidence lines trustworthy, because users do not review those.

**Acceptance gate for every rule change (D-226):** (a) overall accuracy on the combined committed gold rises; (b) neither book drops by more than 1 percentage point; (c) precision of the high-confidence bucket does not drop. Each accepted change bumps `ATTRIBUTION_RULES_VERSION`.

## Global constraints (every task)

- Rules only. No LLM call inside Scribe (PRD S6 stays later). No new dependency.
- Casting logic stays in the Python library (`text/`). `dev/` scripts never get imported by the library.
- Copyright: only public-domain text is committed. The owner's Throne of Magical Arcana EPUB (`D:\Downloads\Throne_o...l_Arcana.epub`, a copyrighted web novel) is used only inside the gitignored `scribe/local-gold/`. Nothing derived from it (excerpts, gold, scores) is committed or quoted in docs.
- Gold anchors are `(book, chapter, block, quote)`, never `sid` (see `spec/fixtures/speakers-gold/README.md`).
- No bundle-format change. If a fix seems to need one, stop. AGENTS.md requires the spec to change first.
- No em-dashes and no arrow characters. One commit per task, `CAn: short summary`, no attribution lines. Stage only your files; never stage `scribe/local-gold/` or `scribe/tmp/`.
- Test command (in `scribe/`): `uv run pytest <path> -q`. Eval commands run from `scribe/` as `uv run python -m dev.<module> ...`.

---

## CA0: Local workspace and a pipeline check on Arcana (routine, Haiku)

**Why:** proves draft, prelabel and stats run end to end on a modern web-novel EPUB before the gold work starts, without committing anything from it.

**Files:** Modify `.gitignore` (add `scribe/local-gold/`).

**Steps:**
1. `uv run scribe draft "<arcana path>" --work-dir local-gold/arcana/work` (use the exact path from `Get-ChildItem D:\Downloads\Throne_o*Arcana*.epub`).
2. `uv run python dev/make_gold_prelabels.py --script local-gold/arcana/work/script.json --book arcana --cast local-gold/arcana/work/cast.yaml --out local-gold/arcana/prelabels.yaml --target-n 130`.
3. Write `local-gold/arcana/stats.txt`: quote count per rule and per confidence (count from the prelabels file).

**Done when:** all three files exist and `git status --short` shows only `.gitignore` changed.

## CA1: Fetch the two public-domain sources (routine, Haiku)

**Why:** the gold must be reproducible. Anyone can download the same file and get the same anchors.

**Files:** Modify `spec/fixtures/speakers-gold/README.md` (new "Sources" section).

**Steps:** Project Gutenberg is down, so download the EPUBs of Crime and Punishment (Constance Garnett translation) and Pride and Prejudice from Standard Ebooks into `scribe/local-gold/sources/`. That folder is gitignored, so the EPUBs are not committed and the repo stays small. Record in the README for each: the book page URL, the exact EPUB download URL, the file name, byte size and SHA-256 (`Get-FileHash -Algorithm SHA256`), and the download date. Draft both: `uv run scribe draft <epub> --work-dir local-gold/<book-id>/work` with book ids `crime-and-punishment` and `pride-and-prejudice`.

**Done when:** both work dirs hold `script.json` and `cast.yaml`, and the README rows are filled.

## CA2: Eval output for gates (routine, Haiku)

**Why:** the gate must be a command that exits non-zero, not a person comparing numbers by eye. The measured number must also be the speaker that users hear.

**Files:** Modify `scribe/dev/eval_speakers.py`, `scribe/tests/test_eval_speakers.py`; create `scribe/dev/casting_gate.py`, `scribe/tests/test_casting_gate.py`.

**Steps (test-first):**
1. Read `eval_speakers.py`. If no predictor scores the canonical speaker after cast resolution, add `--predictor resolved`: it rebuilds real contexts from `--script` like `mv4-real`, then maps each surface to a canonical name with `text.cast.resolve_speaker` and `--cast <cast.yaml>`, exactly as `dev/make_gold_prelabels.py` does. The eval scores it in strict mode, because the build renders this resolved speaker.
2. Add `--json-out <file>`: overall, per book, per rule and per confidence counts (correct, total), plus a `misses` list (key, excerpt, gold speaker, predicted speaker, rule, confidence).
3. `casting_gate.py --baseline <json> --candidate <json>` prints each of the three gate checks with both numbers and exits 1 if any fails.

**Done when:** `uv run pytest tests/test_eval_speakers.py tests/test_casting_gate.py -q` passes.

## CA3: Re-anchor the Crime and Punishment gold (routine, Haiku; output reviewed)

**Why:** the 107 hand labels are the most valuable data here. Only their anchors are stale. Speakers must not change.

**Files:** Create `scribe/dev/reanchor_gold.py`, `scribe/tests/test_reanchor_gold.py`; modify `spec/fixtures/speakers-gold/crime-and-punishment-2ch.yaml`.

**Steps (test-first):**
1. The script loads the old gold and the new draft `script.json`, finds each entry's `excerpt` in the new quotes (normalize whitespace, quotes and dashes; search every chapter, because front matter shifts chapter numbers), and writes new `chapter`, `block`, `quote` values. It never edits `speaker`, `surface` or `uncertain`.
2. Entries with zero or several matches are written to `local-gold/crime-and-punishment/reanchor-report.txt` with the candidates, and left out of the new file until resolved.
3. Tests with a tiny synthetic script: unique match, no match, two matches, chapter shift.
4. Resolve the reported entries by reading the context. The orchestrator does this, or sends them to the owner's reviewer LLM in the CA5 format. Every one of the 107 entries ends up anchored or explicitly dropped with a reason in the README.

**Done when:** the tests pass, `uv run python -m dev.eval_speakers --predictor baseline` loads the new file with 107 lines minus documented drops, and the speaker column is byte-identical to before for every kept entry (the script checks this).

## CA4: Crime and Punishment baseline (routine, Haiku)

**Why:** the number every later change is measured against.

**Steps:** run `--predictor resolved` (or `mv4-real --alias-aware` if CA2 found it already user-facing) over the re-anchored gold with `--json-out local-gold/baseline-cp.json`. Record the overall, per rule and per confidence numbers in `docs/test-log.md` and in this plan's "Baselines" section. The log gets numbers only, to stay short, even though the excerpts are public domain.

**Done when:** the numbers are in both places.

## CA5: Blind review packets for Pride and Prejudice (routine, Haiku)

**Why:** the owner's reviewer LLM must label without seeing the rules' guess, so the gold measures the rules instead of copying them.

**Files:** Create `scribe/dev/make_review_packet.py`, `scribe/tests/test_make_review_packet.py`, `spec/fixtures/speakers-gold/REVIEW.md` (the reviewer instructions).

**Packet format** (`local-gold/pride-and-prejudice/packet-NN.md`, 50 quotes per file, chapters taken in order from the first chapter until at least 150 quotes are covered):
- A header with the book, the list of character names found by the draft (`cast.yaml` character keys and aliases; no per-quote data), and the instructions from REVIEW.md pasted in full.
- Per quote: an `id` (`ch<chapter>-b<block>-q<quote>`), the two paragraphs before, the paragraph holding the quote with the quote marked `[[ ]]`, and the two paragraphs after. A packet never shows the predicted speaker, rule or confidence.

**REVIEW.md tells the reviewer:** answer only with a YAML list, one item per id: `id`, `speaker` (canonical full name as the novel establishes it, for example "Elizabeth Bennet", or a short description such as "a servant" for unnamed speakers), `uncertain` (true when the text does not settle it), `reason` (one sentence citing the words that decide it). Do not guess from position alone. Do not skip ids.

**Steps (test-first):** write tests that check a packet contains no field from the predictions, every quote appears exactly once across packets, and ids round-trip to gold anchors.

**Done when:** the tests pass and the packet files exist locally.

## CA6: Owner runs the reviewer LLM (owner step)

Paste each packet into the reviewer LLM and save each answer as `local-gold/pride-and-prejudice/labels-NN.yaml`.

## CA7: Compare, second look, write the gold (routine, Haiku)

**Why:** only disagreements need a second opinion; agreements between a blind reviewer and the rules are strong evidence.

**Files:** Create `scribe/dev/compare_labels.py`, `scribe/tests/test_compare_labels.py`; create `spec/fixtures/speakers-gold/pride-and-prejudice-<n>ch.yaml`.

**Steps (test-first):**
1. Join labels to rule predictions by id (names compared after strip and casefold, plus the cast aliases).
2. Agreements become gold entries directly (`uncertain` from the reviewer).
3. Disagreements go to `second-look.md` in the CA5 format plus two candidates shown as "Label A" and "Label B" in random order with a fixed seed, so neither is marked as the rules' answer. The owner runs the reviewer on it (as CA6) and saves `second-look-labels.yaml`; the script then writes those entries. A line the reviewer marks `uncertain` stays in the gold with `uncertain: true`. The README excludes such lines from accuracy.
4. Write the gold YAML with `book: pride-and-prejudice` and the `excerpt` field, because Pride and Prejudice is public domain.

**Done when:** tests pass and `uv run python -m dev.eval_speakers --predictor baseline` loads both gold files.

## CA8: Combined baseline and failure groups (routine, Haiku)

**Why:** the failure groups decide which rule tasks exist. Without them the next tasks would be guesses.

**Steps:** run the eval over both books to `local-gold/baseline.json`. Group the misses by (rule that fired, kind of error: wrong person, should have been unknown, missed a speaker) and count them. Write the table, largest group first, with two public-domain example excerpts per group, into this plan's "Failure groups" section, and the numbers into `docs/test-log.md`.

**Done when:** the section is filled. The orchestrator then writes one CA9-n task per group (template below), largest first, and stops for the owner if a group needs a bundle or API change.

## CA9-n: Rule fix template (routine, Haiku; Sonnet after two failed gate runs)

**Why:** one failure group per task keeps each change small and its gate result explainable.

**Files:** `scribe/text/attribution.py` and/or `scribe/text/speakers.py`; their tests (`tests/test_attribution.py`, `tests/test_speakers.py`, `tests/test_attribution_cue.py`).

**Steps:**
1. Add failing unit tests built from the group's public-domain examples. Short invented sentences in the same pattern are fine.
2. Change the rule. Keep the rule order and the confidence meanings unless the task says otherwise.
3. Bump `ATTRIBUTION_RULES_VERSION`.
4. Run the eval to `local-gold/candidate.json` and `uv run python -m dev.casting_gate --baseline local-gold/baseline.json --candidate local-gold/candidate.json`.
5. Run the Arcana pipeline check from CA0 again and note any big change in rule counts (local only).

**Done when:** unit tests pass, `uv run pytest -q` is green, and the gate exits 0. Then the candidate becomes the new baseline. Copy the json and record the numbers in `docs/test-log.md`.

## CA10: Spec for the attribution review screen (routine, Opus or Sonnet; docs only)

**Why:** the Tauri plan's TS16 waits on this. The screen should make the biggest remaining failure groups fast to fix.

**Steps:** from the final failure groups, write TS16's scope in `docs/plans/V4-TauriShell.md`: what the screen shows, which filters it needs, and any new API route, which goes into `docs/api.md` section 9 first. Mark TS16 routine or high-risk.

## Baselines (CA4, CA8 and each CA9-n fill this)

| Date | Rules version | Books | Overall | High-confidence precision | Notes |
|---|---|---|---|---|---|
| 2026-11-30 | 3 | C&P (105 lines) | 13/105 = 12.4% | 3/13 = 23.1% | CA4, `--predictor resolved`. Per rule: explicit 3/13, pronoun 4/28, continuation 0/20, fallback 6/44. All 92 misses are a default voice against a gold name absent from the cast; gold labels need blind review (see test-log). |

## Failure groups (CA8 fills this)

| Group | Rule fired | Error kind | Misses | Example excerpts |
|---|---|---|---|---|
