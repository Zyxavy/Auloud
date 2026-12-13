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
4. Run the eval with a names map per book (`--names ../spec/fixtures/speakers-gold/names/<book>.yaml` after each `--book`, D-228) to `local-gold/candidate.json` and `uv run python -m dev.casting_gate --baseline local-gold/baseline.json --candidate local-gold/candidate.json`.
5. Run the Arcana pipeline check from CA0 again and note any big change in rule counts (local only).

**Done when:** unit tests pass, `uv run pytest -q` is green, and the gate exits 0. Then the candidate becomes the new baseline. Copy the json and record the numbers in `docs/test-log.md`.

## CA9-1: In-cast speaker given a default voice (routine, Haiku; Sonnet after two failed gate runs)

**Group:** "In-cast speaker given a default voice", 37 misses at CA8 (P&P 36, C&P 1). Per rule: continuation 19, fallback 8, explicit 7, pronoun 3. The gold speaker is a cast key (Mrs. Bennet 27, Elizabeth Bennet 9 through the names map, C&P `default_female` 1), but the rule returns a default voice, often of the wrong gender.

**Examples:** P&P 1.7 (explicit, "My dear Mr. Bennet," ... "said his lady", predicted `default_male`); P&P 1.9 (fallback, "for Mrs. Long has just been here, and she told me all about it.", predicted `default_male`).

**Steps:** the CA9-n template, with these points:
1. Start with the explicit misses: find why a tag like "said his lady" or a named tag does not resolve to the cast key (tag parsing, the name lookup, or the alias table). Then check whether continuation and fallback inherit the default voice from that first miss, since a fixed explicit line may fix the following lines for free. Re-measure before touching continuation.
2. A default voice must never take the opposite gender of a gender cue in the tag ("his lady", "she", "her mother"). Add a unit test for that.
3. Do not change the draft cast or the gold. The Mr. Bennet alias merge is out of scope (owner decision, see Failure groups).

**Done when:** the template's gate passes and the group count in a fresh grouping of `candidate.json` is lower than 37, with no other group growing by more than 2.

## CA9-2: Mrs. Bennet over-predicted for another person (routine, Haiku; Sonnet after two failed gate runs)

**Group:** "Mrs. Bennet over-predicted for another person", 29 misses at CA8, all P&P. Per rule: continuation 15, fallback 7, pronoun 6, alternation 1. Gold is Elizabeth 7, Jane 6, Charles Bingley 5, Darcy 4, Charlotte 4, Lydia 2, Sir William 1.

**Examples:** P&P 2.28 (fallback, gold Lydia Bennet): "I am not afraid; for though I am the youngest, I'm the tallest."; P&P 3.9 (pronoun, gold Charles Bingley): "I must have you dance. I hate to see you standing about by yourself in this ...".

**Steps:** the CA9-n template, run after CA9-1 lands (CA9-1 may change these counts; regroup first and use the new numbers). Points:
1. Trace the six Jane lines (P&P 4.3 to 4.11) first. Find out whether the draft alias "Miss Bennet" to Mrs. Bennet feeds them. If it does, those lines are a cast issue: move them to the owner list and leave them out of this task.
2. For the rest, find where continuation, fallback and pronoun keep the last named speaker across a scene or paragraph change, a new named addressee, or a pronoun of the other gender ("he" for Mr. Bingley). Prefer lowering confidence or returning a default voice over keeping a stale speaker when the evidence conflicts.
3. Keep the rule order and the confidence meanings.

**Done when:** the template's gate passes and the group count is lower than its post-CA9-1 value, with no other group growing by more than 2.

**Not rule tasks (owner, from CA8):** speakers absent from the cast (108) and the unreviewed C&P gold; the Mr. Bennet alias merge (29), which may touch the cast format and the spec; name form only (10), which needs a rerun with the names map; "Other named wrong person" (6), to be checked line by line after CA9-2.

## CA9-3: Fix continuation marking in the eval harness (routine, Sonnet)

**Why:** `dev/real_contexts.py` marks a paragraph as continued whenever the previous paragraph ended with dialogue, even when that quote closed. `text/dialogue.py` (the draft path) marks it only when the quote is still open. The eval therefore lets continuation copy a speaker, and its confidence, onto the next person, so gate check (c) is unreliable (D-230).

**Files:** `scribe/dev/real_contexts.py`, `scribe/tests/test_real_contexts.py`.

**Steps:**
1. Add a failing test: a paragraph whose quote closes, followed by a paragraph that opens with a quote, is not continued; a paragraph whose quote is still open at its end is.
2. Change the `continued` reconstruction to match `text/dialogue.py` (the quote is still open at the end of the previous paragraph).
3. Re-measure the current baseline code with names maps and write the new numbers to `local-gold/baseline.json`; record old and new numbers in `docs/test-log.md` and a Baselines row.

**Done when:** tests pass, `uv run pytest -q` is green, and the owner has reviewed the new baseline numbers.

## CA9-4: Standalone quotes after narration

An open quotation carries its speaker into the next paragraph. Intervening narration interrupts a sequence of alternating speakers. When a paragraph ends with a colon or dash, use its final sentence as a lead-in only if the main speech verb has a named subject. Accepting pronouns across this boundary lost two correct answers in Crime and Punishment. The stricter rule passed all four checks against the CA9-3 scores.

## CA10: Review in Overrides

Use the [TS16 review controls](V4-TauriShell.md#ts16-attribution-review-in-overrides) to find generic voices and repeated assignments across the book. Search and reassignment use the [cast API](../api.md). Local suggestions remain experimental and require an explicit decision for each quote.

## Baselines (CA4, CA8 and each CA9-n fill this)

| Date | Rules version | Books | Overall | High-confidence precision | Notes |
|---|---|---|---|---|---|
| 2026-11-30 | 3 | C&P (105 lines) | 13/105 = 12.4% | 3/13 = 23.1% | CA4, `--predictor resolved`. Per rule: explicit 3/13, pronoun 4/28, continuation 0/20, fallback 6/44. All 92 misses are a default voice against a gold name absent from the cast; gold labels need blind review (see test-log). |
| 2026-12-03 | 3 | C&P (105) + P&P (149), 25 uncertain excluded | 35/254 = 13.8% | 14/69 = 20.3% | CA8, `--predictor resolved`, no names map, `local-gold/baseline.json`. Per rule: explicit 12/56, pronoun 8/42, alternation 0/5, continuation 4/79, fallback 11/72. By book: C&P 13/105, P&P 22/149. 108 of 219 misses are a gold name absent from the cast (91 C&P, 17 P&P); 37 are an in-cast speaker given a default voice and 29 are Mrs. Bennet over-predicted (rule failures, see Failure groups). |
| 2026-12-03 | 4 | C&P (105) + P&P (149), 25 uncertain excluded | 36/254 = 14.2% | 14/59 = 23.7% | CA9-1, `--predictor resolved`, no names map, `local-gold/baseline.json` (promoted from candidate). Per rule: explicit 12/48, pronoun 8/49, alternation 0/5, continuation 5/79, fallback 11/72, unknown 0/1. By book: C&P 13/105, P&P 23/149. In-cast default voice 37 to 35; the other changes move lines between groups (see test-log). |
| 2026-12-03 | 5 | C&P (105) + P&P (149), 25 uncertain excluded | 52/254 = 20.5% | 30/89 = 33.7% | CA9-2, `--predictor resolved`, names maps, D-228 (CA9-1 re-measured with names maps: 47/254, high 21/59), `local-gold/baseline.json` (promoted from candidate). Gate (c) failed, accepted by owner, D-230. Per rule: explicit 24/70, pronoun 10/53, alternation 2/6, continuation 7/64, fallback 9/53, unknown 0/8. By book: C&P 12/105, P&P 40/149. Strict (no names map): 32/254, high 14/89. Mrs. Bennet over-predicted 29 to 2; other named wrong person 7 to 33 (see test-log). |
| 2026-12-07 | 5 | C&P (105) + P&P (149), 25 uncertain excluded | 52/254 = 20.5% | 24/70 = 34.3% | CA9-3, production continuation parser, same names maps and gold fingerprint. By book C&P 12/105, P&P 40/149. Local result in `scribe/local-gold/baseline.json` for this worktree. |
| 2026-12-13 | 6 | C&P (105) + P&P (149), 25 uncertain excluded | 53/254 = 20.9% | 25/71 = 35.2% | CA9-4, resolved with the CA9-3 casts and names maps. C&P 12/105, P&P 41/149. All 279 anchors matched. |

With the same names maps and scripts, `--predictor mv4-real` scored the speaker names before cast resolution. It matched 109/254 certain lines, including 61/71 high-confidence lines. By book, it matched 38/105 in Crime and Punishment and 71/149 in Pride and Prejudice. The [local suggestion study](../perf/local-speaker-review-2026-12-13.md) uses separate casts to measure the effect of adding missing names.

## Failure groups (CA8)

Combined run, 2026-12-03, rules version 3: 219 misses over 254 certain gold lines (25 uncertain lines excluded). Every miss is "wrong person": the predictor never returned `unknown` and the gold has no `unknown` line, so "should have been unknown" and "missed a speaker" are 0 in this data. Causes were recomputed from `local-gold/baseline.json`, the P&P draft `cast.yaml` (keys and aliases) and the names map. Largest cause first; counts sum to 219. Examples are public domain.

| Cause | Misses | Books | Per rule | Example excerpts |
|---|---|---|---|---|
| Speaker absent from the cast (C&P) | 91 | C&P 91 | fallback 38, pronoun 23, continuation 20, explicit 10 | C&P 2.16 (explicit, gold the old woman, predicted default_female): “I remember, my good sir, I remember quite well your coming here,”<br>C&P 2.25 (fallback, gold the old woman, predicted default_male): “I’ve brought something to pawn here,” |
| In-cast speaker given a default voice | 37 | C&P 1, P&P 36 | continuation 19, fallback 8, explicit 7, pronoun 3 | P&P 1.7 (explicit, gold Mrs. Bennet, predicted default_male): "My dear Mr. Bennet,"<br>P&P 1.9 (fallback, gold Mrs. Bennet, predicted default_male): "for Mrs. Long has just been here, and she told me all about it." |
| Mrs. Bennet over-predicted for another person | 29 | P&P 29 | continuation 15, fallback 7, pronoun 6, alternation 1 | P&P 2.28 (fallback, gold Lydia Bennet, predicted Mrs. Bennet): "I am not afraid; for though I am the youngest, I'm the tallest."<br>P&P 3.9 (pronoun, gold Charles Bingley, predicted Mrs. Bennet): "I must have you dance. I hate to see you standing about by yourself in this ... |
| Alias merge, default voice (Mr. Bennet) | 19 | P&P 19 | continuation 14, fallback 3, explicit 2 | P&P 1.12 (fallback, gold Mr. Bennet, predicted default_male): "You want to tell me, and I have no objection to hearing it."<br>P&P 1.17 (continuation, gold Mr. Bennet, predicted default_male): "Is he married or single?" |
| Speaker absent from the cast (P&P) | 17 | P&P 17 | explicit 14, continuation 2, fallback 1 | P&P 2.11 (continuation, gold Kitty Bennet, predicted default_female): "I do not cough for my own amusement,"<br>P&P 5.10 (explicit, gold Charlotte Lucas, predicted default_female): "My overhearings were more to the purpose than yours, Eliza," |
| Alias merge, predicted Mrs. Bennet (Mr. Bennet) | 10 | P&P 10 | explicit 3, fallback 3, continuation 2, pronoun 2 | P&P 2.7 (explicit, gold Mr. Bennet, predicted Mrs. Bennet): "and I am glad to find that you do not depend on her serving you."<br>P&P 2.19 (continuation, gold Mr. Bennet, predicted Mrs. Bennet): "What can be the meaning of that emphatic exclamation?" |
| Name form only | 10 | P&P 10 | explicit 6, continuation 2, alternation 2 | P&P 2.5 (explicit, gold Elizabeth Bennet, predicted Elizabeth): "But you forget, mama,"<br>P&P 6.47 (alternation, gold Fitzwilliam Darcy, predicted Mr. Darcy): "I should imagine not." |
| Other named wrong person | 6 | P&P 6 | explicit 2, alternation 2, continuation 1, fallback 1 | P&P 2.6 (continuation, gold Mrs. Bennet, predicted Elizabeth): "I do not believe Mrs. Long will do any such thing. She has two nieces of her...<br>P&P 6.23 (explicit, gold Elizabeth Bennet, predicted Mr. Darcy): "Very well; if it must be so, it must." |

Cause notes:

- Speaker absent from the cast (C&P) (91): Gold names the old woman 48, Marmeladov 17, the orator 16, the poor woman 10; none is a cast key, so a default voice is the best the predictor can do. Cast/gold vocabulary, not a rule failure. The C&P gold labels are also still unreviewed.
- In-cast speaker given a default voice (37): Gold is a cast key (Mrs. Bennet 27, Elizabeth Bennet 9 via the names map, C&P default_female 1) but the rule produced a default voice, often of the wrong gender (e.g. P&P 1.7 "said his lady" gives default_male). Rule failures.
- Mrs. Bennet over-predicted for another person (29): Predicted Mrs. Bennet where gold is Elizabeth 7, Jane 6, Charles Bingley 5, Darcy 4, Charlotte 4, Lydia 2, Sir William 1. The rule keeps or picks the last named speaker. The Jane examples (P&P 4.3 to 4.11) have no "Miss Bennet" in the nearby text, so the draft alias Miss Bennet to Mrs. Bennet does not obviously explain them. Mostly rule failures (continuation, fallback, pronoun).
- Alias merge, default voice (Mr. Bennet) (19): Gold is Mr. Bennet, which the draft cast merges into Mrs. Bennet as an alias, and the rule gave a default voice. Draft-cast issue for the owner.
- Speaker absent from the cast (P&P) (17): Gold names Charlotte Lucas 10, Jane Bennet 4, Mary Bennet 2, Kitty Bennet 1. None is a cast key (Jane and Kitty are not aliased either), so a default voice is the best the predictor can do. Cast vocabulary.
- Alias merge, predicted Mrs. Bennet (Mr. Bennet) (10): Gold is Mr. Bennet and the prediction is Mrs. Bennet, which is the cast alias doing what it was told. Draft-cast issue for the owner.
- Name form only (10): Right person, different surface: Elizabeth vs Elizabeth Bennet 3, Mr. Darcy vs Fitzwilliam Darcy 4, Miss Bingley vs Caroline Bingley 3. Rerun with the names map; not a rule or cast problem.
- Other named wrong person (6): Mixed: Mr. Darcy for Elizabeth 2 and Sir William 1, Elizabeth for Mrs. Bennet 1, Caroline 1 and Darcy 1. Too few to group; likely rule errors, review per line.

Same 219 misses by rule fired (secondary view):

| Rule fired | Misses (all wrong person) |
|---|---|
| continuation | 75 |
| fallback | 61 |
| explicit | 44 |
| pronoun | 34 |
| alternation | 5 |

Which causes become CA9 rule tasks:

- Rule tasks: "In-cast speaker given a default voice" (37) and "Mrs. Bennet over-predicted for another person" (29). 66 misses, all in P&P, and "Other named wrong person" (6) can be folded in after a per-line look. Continuation is the biggest rule inside both (19 and 15).
- Not rule tasks: speakers absent from the cast (91 C&P + 17 P&P = 108) and the unreviewed C&P gold are cast/gold work; "name form only" (10) needs a rerun with the names map; the alias merge of Mr. Bennet into Mrs. Bennet (19 + 10 = 29) is a draft-cast issue for the owner. Changing alias handling could touch the spec (bundle or cast format), so stop and ask before touching it.
