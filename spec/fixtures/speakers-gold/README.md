# speakers-gold: speaker-attribution gold sets (Slice 4 MV1)

Hand-labelled dialogue lines Scribe's attribution rules (MV2-MV4) are scored
against. One YAML file per book chapter; one entry per dialogue line
("quoted speech"):

```yaml
- book: crime-and-punishment  # optional string: source-book id (alias: `source`);
  chapter: 1        # required int: chapter index (1-based, draft numbering)
  block: 8          # required int: block id within the chapter (draft numbering)
  quote: 1          # required int: quote number within the block (1-based, open-quote order)
  excerpt: "..."    # required non-empty string: short identifying substring
  speaker: "..."    # required non-empty string: true speaker, CANONICAL name (best effort)
  surface: "he"     # optional non-empty string: surface form the text uses (MV4)
  uncertain: true   # optional bool, default false: label is a real guess
```

`book` (or its alias `source`) is optional and defaults to `""` so MV1-era
files without it still load; when both appear they must agree. New entries
should always set it: the anchor is `(book, chapter, block, quote)`.

## Anchor rule

Entries anchor on `(book, chapter, block, quote number)`, never on `sid`.
Sentence ids shift whenever splitting rules change; block ids and quote
order do not (Slice 4 plan, section 4, decision 2). The excerpt is
documentary (a prefix when the quote runs longer); the key is the anchor.

## Speaker labels

Use the character's true CANONICAL name when the novel makes it certain,
even if the chapter itself only says "the young man" / "he" (resolved via
speech tags and context). Predictors must output these canonical names
exactly; alias resolution arrives in MV5 (`cast.yaml`), and until then the
harness matches exactly (strip + casefold) with no alias matching. Mark
anything genuinely ambiguous `uncertain: true` rather than guessing silently.

## Scoring modes (MV4)

Strict mode (default) matches the canonical `speaker` only. Alias-aware
mode (`--alias-aware`, or `evaluate(..., alias_aware=True)`) additionally
accepts the entry's `surface` form: the surface text the book actually uses
for that line (`"he"`, `"the young man"`). Record `surface` when the text
does not name the character canonically, so MV4 surface-emitting predictors
are not scored wrong; a genuinely different canonical name is still wrong
in both modes. MV5 resolution maps surfaces to canonical names, after which
strict mode scores everything again.

## MV2 dialogue notes

MV2's detector (`scribe/text/dialogue.py`) numbers dialogue quotes per
block in open-quote order, matching this anchor. Multi-sentence quotes stay
one entry (block 11 quote 2 spans many sids but is a single line here), and
scare-quote emphasis is not dialogue at all (see below).

## Current content (CP1, re-anchored in CA3)

`crime-and-punishment-2ch.yaml`: 105 dialogue lines from C&P Part I
chapters 1-2, anchored to the Standard Ebooks draft (chapters 2-3; see
"Re-anchor" below), 0 uncertain. Originally hand-labelled as 107 lines on a
local 2-chapter EPUB. Caveat (V4 Casting CA4): many speaker values match
the MV4 rule surfaces ("the old woman", "the orator") rather than canonical
names, and spot checks found wrong labels; treat the set as unreviewed.
Excerpts are full quote texts (documentary; the anchor is the key).
Unattributable lines (interior thought, unattributed shouts) keep the
generic voice the pipeline renders (`default_female`/`default_male`);
see D-040. This file supersedes and replaces the MV1 5-line seed, whose
true-speaker convention conflicted on the same keys.

Deliberately excluded: chapter 2 (old chapter 1) block 12 quotes 1-2 ("hideous", "rehearsal") are
scare quotes on narration, not spoken dialogue.

Historical (old anchors): real-text accuracy (`--predictor mv4-real`, strict) 99/107
= 92.5%; all 8 gaps are unknown-speaker convention lines, zero
wrong-person errors. Full table in `docs/archive/v1/test-log.md` (CP1 entry).

## Re-anchor to the Standard Ebooks edition (V4 Casting, CA3)

`crime-and-punishment-2ch.yaml` was re-anchored with `dev/reanchor_gold.py`
to the CA1 Standard Ebooks EPUB (see Sources): 105 of 107 lines kept, speaker,
surface and uncertain fields byte-identical (checked by the script). Front
matter shifts every chapter by one (old chapter 1 is now chapter 2); block and
quote numbers did not change, except the merged second song (old chapter 1
block 55 is now chapter 2 block 54). 13 lines were anchored by hand through
`reanchor/crime-and-punishment-resolutions.yaml` (committed; a subfolder so the gold loader skips it, so the re-anchor
reproduces with `dev.reanchor_gold --resolutions`) (spelling differences such as copecks/kopecks, and short
excerpts that recur elsewhere in the book). Two lines were dropped:

- old chapter 1 block 53 quote 1 (second half of the drunk man's song): the new
  edition merges both song lines into one quote, now anchored by old block 52.
- old chapter 1 block 56 quote 1 (second half of the second song): same reason,
  merged into the quote anchored by old block 55.

## Sources (V4 Casting, CA1)

The V4 gold anchors on these exact Standard Ebooks EPUBs (Project Gutenberg
was down). They are not committed: download them into
`scribe/local-gold/sources/` (gitignored) and check the SHA-256 before
drafting. Draft with `uv run scribe draft local-gold/sources/<file>
--work-dir local-gold/<book-id>/work` from `scribe/`; the draft writes
`script.json` and `cast.yaml` into a `<uuid>/` folder under that work dir.

| Book id | Title | Book page | EPUB download | File name | Bytes | SHA-256 | Downloaded |
|---|---|---|---|---|---|---|---|
| crime-and-punishment | Crime and Punishment (Constance Garnett translation) | https://standardebooks.org/ebooks/fyodor-dostoevsky/crime-and-punishment/constance-garnett | https://standardebooks.org/ebooks/fyodor-dostoevsky/crime-and-punishment/constance-garnett/downloads/fyodor-dostoevsky_crime-and-punishment_constance-garnett.epub (fetched with `?source=download`) | `fyodor-dostoevsky_crime-and-punishment_constance-garnett.epub` | 1217870 | `7A0D381FA51C5BEB156B5ABFF0193C61DDCD040141E9F25ECE5C1482AFDBC7FE` | 2026-11-30 |
| pride-and-prejudice | Pride and Prejudice | https://standardebooks.org/ebooks/jane-austen/pride-and-prejudice | https://standardebooks.org/ebooks/jane-austen/pride-and-prejudice/downloads/jane-austen_pride-and-prejudice.epub (fetched with `?source=download`) | `jane-austen_pride-and-prejudice.epub` | 831931 | `BC41E616C102D33C4C37B91BAAA0C87AF9C73838F32D4C75C600939B1C7EA587` | 2026-11-30 |

## Pride and Prejudice gold (V4 Casting CA7)

`pride-and-prejudice-6ch.yaml`: all 174 dialogue quotes of chapters 1-6 of the
Standard Ebooks edition (see Sources), 25 marked uncertain. Labelled blind by an
LLM reviewer (Claude Haiku 5.5, medium effort) from `dev/make_review_packet.py`
packets that show no rule output. 33 labels agreed with the attribution rules
and were kept; the 141 disagreements got a blind second look choosing between
both answers in seeded random order (`dev/compare_labels.py`). Speakers are
canonical names from `names/pride-and-prejudice.yaml`; unnamed speakers use the
generic voices (D-040). Score with `--names` so cast keys and gold names meet.
Never match through the draft `cast.yaml` aliases: the draft merges Mr. Bennet
into Mrs. Bennet and Mr. Bingley into Miss Bingley.

Caveat: the reviewer calls were split into parallel batches, and uncertainty is
calibrated unevenly between them (one second-look batch marked 23 of 47 uncertain,
the others 1 and 0), so some tag-less lines are uncertain here only by batch.
