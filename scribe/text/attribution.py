# Auloud Scribe: turns ebooks into multi-voice audiobooks (PC tool).
# Copyright (C) 2026 Zyxavy
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU Affero General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
# GNU Affero General Public License for more details.
#
# You should have received a copy of the GNU Affero General Public License
# along with this program.  If not, see <https://www.gnu.org/licenses/>.

"""Rule-based speaker attribution with confidence (Slice 4 MV4).

Wraps the MV3 candidate APIs (:func:`text.speakers.extract_candidates`,
gender/alias helpers) and applies the plan's priority rules in exact order,
each with a confidence. Entry point is :func:`attribute_quotes`, which walks
one chapter's :class:`text.speakers.QuoteContext` entries in reading order
and returns an :class:`Attribution` per quote. Output surfaces are the tag
text as written (``"he"``, ``"the young man"``, ``"Alice"``); canonical
names arrive in MV5 via ``cast.yaml``. The eval harness scores these in
alias-aware mode against each gold entry's ``surface`` field.

Rules (plan order):

1. **explicit** (high): a non-pronoun candidate in a narration sentence
   adjacent to the quote, same block, either side. A speech tag ending in
   a colon or dash can introduce a standalone quote in the next paragraph.
   ``person-entity``
   candidates (listeners such as ``"Bob"`` in ``"whispered to Bob"``) never
   win; they stay emitted by MV3 for character discovery.
2. **pronoun** (medium): a he/she tag resolved to the most recent history
   speaker whose gender hint agrees (a known hint that disagrees rejects the
   match; an ``unknown`` hint accepts it).
3. **alternation** (medium): the quote sits in a dialogue-only block (same
   book and chapter as the previous quote), the last two attributed
   speakers are distinct and known, and the run is established: either the
   previous quote is also in a dialogue-only block, or it just completed
   the pair via an explicit/pronoun tag. The speaker is the other one.
   A new turn must start in the next block. Open quotes carry on, and
   intervening narration breaks the run.
4. **continuation**: the MV2 ``continued`` flag is set, so the speaker (and
   confidence) carry over from the immediately previous quote. Chains link
   via adjacency (previous entry in reading order, same book and chapter);
   one MV2 ``QuoteInfo`` per block makes each link its own entry.
5. **fallback** (low): the previous dialogue speaker. With no history the
   speaker is ``"unknown"`` (rule ``"unknown"``, low).

Positional choice (MV3 review): Candidate carries no token offsets, and
adjacency needs quote-relative positions, so this module does a focused
block re-parse per block with :func:`text.dialogue.split_paragraph_dialogue`
(cached, one parse per block no matter how many quotes it holds) and reads
adjacency off sentence order. Extending Candidate with spans would still
need the quote spans, which live in dialogue's private regions, so the
re-parse reuses tested logic instead of forking it. Because only the
adjacent *narration* sentences are parsed for tags, speech-verb subjects
*inside* the quote (``'"He said he would come," she whispered'`` yields an
inner ``He`` in MV3) can never compete: the tag always wins by position.

Tie-breaks (documented, deterministic): the narration sentence after the
quote is checked before the one before it (``"B," Y said`` beats a
previous quote's trailing tag); conjoined subjects (``"Alice and Robert
said"``) take the first surface; first-person tags (``"I said"``) are
pronouns, match no he/she rule, and fall through to MV5 ``first_person``
handling. A preceding narration tag can belong to a neighbouring quote in
crowded multi-quote blocks; the following-first order only mitigates this,
so crowded blocks stay review candidates via confidence.
"""

from __future__ import annotations

import re
from collections.abc import Sequence
from dataclasses import dataclass, field
from typing import Any

from text.dialogue import (
    DIALOGUE,
    NARRATION,
    ParagraphDialogue,
    split_paragraph_dialogue,
)
from text.speakers import (
    GENDER_MALE,
    GENDER_UNKNOWN,
    SOURCE_PERSON_ENTITY,
    SPEECH_VERBS,
    Candidate,
    QuoteContext,
    extract_candidates,
    is_pronoun,
    normalize_name,
    pronoun_gender,
    relation_gender,
)

#: Attribution rules version for MV6 draft staleness (stored in script.json).
#: Bump this integer ONLY when MV2-MV4 logic changes in a way that alters
#: attribution results: dialogue splitting (text/dialogue.py), candidate
#: extraction (text/speakers.py: SPEECH_VERBS, TITLE_RE, gender lists,
#: alias rules), or the priority rules/tie-breaks below. Do NOT bump for
#: comment/doc-only edits, for MV5 cast.py changes (resolution lives in
#: build, not draft), or for report formatting. A bump re-drafts every book
#: once via build's ensure_script (source hash OR version mismatch).
#: Version 2: MV7 review fix carries ``split_pair`` onto narration tags in
#: draft output (previously only dialogue halves kept the link), so old
#: scripts lose the tag pause without a re-draft.
#: Version 3: draft persists the per-quote ``emotion`` tag mined from the
#: attribution cue. Older scripts lack the field, so ``--emotion`` would be
#: inert on them until a manual re-draft; the bump re-drafts once.
#: Version 4 (CA9-1): gender hints read the noun and title of a surface
#: ("his lady" is female, "Miss Lucas" is female) before nearby pronouns,
#: and a possessive kin tag ("said his lady") resolves like a gendered
#: pronoun instead of being taken as a name.
#: Version 5 (CA9-2): an inverted tag ("replied Elizabeth,", "cried a young
#: Lucas") names its speaker (the model reads the name as an object), and
#: speaker history resets at a chapter boundary, so pronoun, alternation and
#: fallback never keep a stale speaker from the previous chapter. A pronoun
#: tag ends its sentence's explicit search (a titled name after it is a
#: listener), and a pronoun prefers a speaker named earlier in its own block.
#: Version 6: distinguish new turns, open quotes and separate lead-in tags.
ATTRIBUTION_RULES_VERSION = 6

#: Confidence levels the rules produce (match the eval harness display order).
CONFIDENCE_HIGH = "high"
CONFIDENCE_MEDIUM = "medium"
CONFIDENCE_LOW = "low"

#: Rule labels, in plan priority order (``unknown`` is the no-history fallback).
RULE_EXPLICIT = "explicit"
RULE_PRONOUN = "pronoun"
RULE_ALTERNATION = "alternation"
RULE_CONTINUATION = "continuation"
RULE_FALLBACK = "fallback"
RULE_UNKNOWN = "unknown"

RULES_IN_ORDER: tuple[str, ...] = (
    RULE_EXPLICIT,
    RULE_PRONOUN,
    RULE_ALTERNATION,
    RULE_CONTINUATION,
    RULE_FALLBACK,
    RULE_UNKNOWN,
)

#: Speaker used when no history exists to fall back to.
UNKNOWN_SPEAKER = "unknown"


@dataclass
class AttributionCue:
    """Cues mined from an attribution clause for prosody nudges.

    ``verb_lemma`` is the lemma of the speech verb governing the clause (or
    ``None`` when no speech verb is present). ``adverbs`` holds adverb tokens
    whose dependency head is that speech verb (``advmod``), in token order.
    ``clause`` is the narration sentence text carrying the attribution.
    ``quote_sentence_ids`` lists the sentence ids governed by this cue.
    """

    verb_lemma: str | None
    adverbs: list[str] = field(default_factory=list)
    clause: str = ""
    quote_sentence_ids: list[int] = field(default_factory=list)


@dataclass(frozen=True)
class Attribution:
    """One attributed quote: surface speaker, confidence, and the rule used.

    Anchored on ``(book, chapter, block, quote)``, never on ``sid``.
    ``gender`` is the MV3 hint for the winning surface (male/female/unknown;
    pronoun-rule hits carry the pronoun gender); MV6 draft uses it for the
    cast palette vote, and MV7 build may reuse it for generic fallback.
    Defaults to unknown so older constructions keep working.
    """

    book: str
    chapter: int
    block: int
    quote: int
    speaker: str
    confidence: str
    rule: str
    gender: str = "unknown"
    cue: AttributionCue | None = None

    @property
    def key(self) -> tuple[str, int, int, int]:
        """Stable anchor matching the gold entries."""
        return (self.book, self.chapter, self.block, self.quote)


@dataclass
class _HistoryEntry:
    """One past attribution: surface speaker, gender hint, confidence, rule."""

    speaker: str
    gender: str
    confidence: str
    rule: str


def _surrounding(context: QuoteContext) -> str:
    """Pronoun-proximity text for gender hints (mirrors ``candidates_for``)."""
    return " ".join(
        part for part in (context.prev_text, context.block_text, context.next_text) if part.strip()
    )


def _parse(text: str, nlp: Any | None) -> Any:
    """Parse one tag sentence with the blessed cached model."""
    if nlp is None:
        from text.nlp import load_model

        nlp = load_model()
    return nlp(text.strip())


def _cue_from_doc(doc: Any, text: str) -> AttributionCue | None:
    """Build an :class:`AttributionCue` from an already-parsed ``doc``."""
    verb_token = None
    for token in doc:
        if token.pos_ == "VERB" and token.lemma_.lower() in SPEECH_VERBS:
            verb_token = token
            break
    if verb_token is None:
        return None
    adverbs: list[str] = []
    for child in verb_token.children:
        # Particles ("out" in "cried out") count as modifiers too, so the
        # ``cry out`` rule can fire on real text, not only hand-built cues.
        if child.dep_ in ("advmod", "prt"):
            adverbs.append(child.lemma_.lower())
    return AttributionCue(
        verb_lemma=verb_token.lemma_.lower(),
        adverbs=adverbs,
        clause=text.strip(),
        quote_sentence_ids=[],
    )


def _cue_from_one(text: str, *, nlp: Any | None) -> AttributionCue | None:
    if not text or not text.strip():
        return None
    return _cue_from_doc(_parse(text, nlp), text)


def extract_attribution_cue(
    text: str, *, quote_sentence_ids: list[int] | None = None, nlp: Any | None = None
) -> AttributionCue | None:
    """Build an :class:`AttributionCue` from one attribution-clause text."""
    cue = _cue_from_one(text, nlp=nlp)
    if cue is None:
        return None
    if quote_sentence_ids is not None:
        cue = AttributionCue(
            verb_lemma=cue.verb_lemma,
            adverbs=list(cue.adverbs),
            clause=cue.clause,
            quote_sentence_ids=list(quote_sentence_ids),
        )
    return cue


def _is_dialogue_only(parsed: ParagraphDialogue) -> bool:
    """True when a block's re-parse holds only dialogue sentences."""
    return bool(parsed.sentences) and all(sent.kind == DIALOGUE for sent in parsed.sentences)


def _quote_span(parsed: ParagraphDialogue, quote_no: int) -> tuple[int, int] | None:
    """Sentence index span ``(first, last)`` of one quote, or None."""
    indices = [
        pos
        for pos, sent in enumerate(parsed.sentences)
        if sent.kind == DIALOGUE and sent.quote == quote_no
    ]
    if not indices:
        return None
    return (indices[0], indices[-1])


def _tag_candidates(
    context: QuoteContext,
    parsed: ParagraphDialogue,
    span: tuple[int, int],
    *,
    nlp: Any | None,
) -> tuple[list[Candidate], list[Candidate], AttributionCue | None]:
    """Candidates and cue from the narration sentences around a quote.

    Prefer immediately adjacent narration sentences in the same block:
    index ``last + 1`` when it is narration (the following tag), then index
    ``first - 1`` when it is narration (the preceding tag). Anything else
    except an introductory tag before a standalone quote is out of scope. Each
    adjacent sentence is parsed once; the candidate extraction and the
    emotion cue share that parse. The cue is the following tag's, else the
    preceding tag's (the same following-first order as the tag rules).
    """
    first, last = span
    gender_ctx = _surrounding(context) or None
    following: list[Candidate] = []
    preceding: list[Candidate] = []
    cue: AttributionCue | None = None
    if (
        first == 0 and last == len(parsed.sentences) - 1 and not context.continued
        and context.prev_text.rstrip().endswith((":", "\u2014", "\u2013"))
    ):
        previous = split_paragraph_dialogue(context.prev_text).sentences
        if previous and previous[-1].kind == NARRATION:
            text = previous[-1].text.rstrip(" \t\r\n:\ufeff\u2014\u2013")
            doc = _parse(text, nlp)
            if any(
                token.dep_ == "ROOT" and token.lemma_.lower() in SPEECH_VERBS
                and any(c.dep_ == "nsubj" and c.pos_ == "PROPN" for c in token.children)
                for token in doc
            ):
                cue = _cue_from_doc(doc, text)
                preceding = extract_candidates(text, nlp=nlp, gender_context=gender_ctx, doc=doc)
        return following, preceding, cue
    for idx, is_following in ((last + 1, True), (first - 1, False)):
        if not 0 <= idx < len(parsed.sentences):
            continue
        sentence = parsed.sentences[idx]
        if sentence.kind != NARRATION:
            continue
        doc = _parse(sentence.text, nlp)
        candidates = extract_candidates(
            sentence.text, nlp=nlp, gender_context=gender_ctx, doc=doc
        )
        if is_following:
            following = candidates
        else:
            preceding = candidates
        if cue is None:
            cue = _cue_from_doc(doc, sentence.text)
    return (following, preceding, cue)


def _explicit_tag(following: list[Candidate], preceding: list[Candidate]) -> Candidate | None:
    """First naming candidate: non-pronoun, never a ``person-entity``.

    ``person-entity`` mentions are listeners or bystanders (``"Bob"`` in
    ``"whispered to Bob"``), not speaker claims, so they can never win a
    tag; MV3 keeps emitting them for character discovery. A pronoun or kin
    tag ends its sentence's search (CA9-2): only speech-verb subjects can be
    pronouns and subjects come first, so the titled names after one are
    mentions (``"she said to Mr. Darcy"``).
    """
    for candidates in (following, preceding):
        for cand in candidates:
            if is_pronoun(cand.surface) or relation_gender(cand.surface) != GENDER_UNKNOWN:
                break
            if cand.source == SOURCE_PERSON_ENTITY:
                continue
            return cand
    return None


def _pronoun_tag(
    following: list[Candidate], preceding: list[Candidate]
) -> tuple[Candidate, str] | None:
    """First he/she pronoun candidate plus its gender, or None."""
    for candidates in (following, preceding):
        for cand in candidates:
            gender = pronoun_gender(cand.surface)
            if gender == GENDER_UNKNOWN:
                gender = relation_gender(cand.surface)
            if gender == GENDER_UNKNOWN:
                continue
            return (cand, gender)
    return None


def _resolve_pronoun(
    gender: str,
    history: list[_HistoryEntry],
    *,
    skip_latest: bool = False,
    block_start: int | None = None,
) -> _HistoryEntry | None:
    """Most recent history speaker whose gender hint agrees with ``gender``.

    A known hint that disagrees rejects the match. A known agreeing speaker
    beats an ``unknown`` one (CA9-2); an ``unknown`` hint is accepted only
    when no known speaker agrees (agreement is vacuous when nothing is
    known). ``skip_latest`` drops the most recent agreeing speaker (and
    every line of theirs): a kin tag like "her mother" is not the possessor.
    ``block_start`` (CA9-2) is where the quote's own block begins in
    ``history``: a speaker named earlier in that paragraph wins first, even
    with an unknown gender (``the orator began ... he added``).
    """
    if block_start is not None and skip_latest:
        # A kin tag reads only the history before its paragraph, so every quote
        # sharing that tag gets the same speaker (CA9-2 review).
        history = history[:block_start]
    elif block_start is not None:
        for entry in reversed(history[block_start:]):
            if entry.speaker != UNKNOWN_SPEAKER and entry.gender in (gender, GENDER_UNKNOWN):
                return entry
    pool = [entry for entry in reversed(history) if entry.gender in (gender, GENDER_UNKNOWN)]
    if skip_latest and pool:
        possessor = normalize_name(pool[0].speaker)
        pool = [e for e in pool if normalize_name(e.speaker) != possessor]
    for entry in pool:
        if entry.gender == gender:
            return entry
    return pool[0] if pool else None


_BEAT_PRONOUN_RE = re.compile(r"^\W*(?:(?:as|and|when|while|then)\s+)?(he|she)\b", re.IGNORECASE)


def _beat_gender(parsed: ParagraphDialogue, span: tuple[int, int]) -> str:
    """Gender of a he/she subject opening an adjacent narration sentence, else unknown."""
    first, last = span
    for idx in (last + 1, first - 1):
        if 0 <= idx < len(parsed.sentences) and parsed.sentences[idx].kind == NARRATION:
            match = _BEAT_PRONOUN_RE.match(parsed.sentences[idx].text)
            if match is not None:
                return pronoun_gender(match.group(1))
    return GENDER_UNKNOWN


def attribute_quotes(
    contexts: Sequence[QuoteContext], *, nlp: Any | None = None
) -> list[Attribution]:
    """Attribute every quote in reading order (plan rules 1-5 + unknown).

    ``contexts`` must arrive in reading order (as
    :func:`text.speakers.build_quote_contexts` and the gold loader both
    yield); history (previous speakers, genders, dialogue-only runs,
    continuation chains) builds left to right. Each block's paragraph is
    re-parsed once (cached by ``(book, chapter, block)``) with the MV2
    splitter; sentence-splitting logic is reused, never forked.
    """
    attributions: list[Attribution] = []
    history: list[_HistoryEntry] = []
    parsed_by_block: dict[tuple[str, int, int], ParagraphDialogue] = {}
    prev_context: QuoteContext | None = None
    prev_parsed: ParagraphDialogue | None = None
    block_start = 0

    for context in contexts:
        if prev_context is not None and (prev_context.book, prev_context.chapter) != (
            context.book,
            context.chapter,
        ):
            history = []  # a new chapter is a new scene: never keep a stale speaker
        block_key = (context.book, context.chapter, context.block)
        if prev_context is None or block_key != (
            prev_context.book,
            prev_context.chapter,
            prev_context.block,
        ):
            block_start = len(history)
        parsed = parsed_by_block.get(block_key)
        if parsed is None:
            parsed = split_paragraph_dialogue(
                context.block_text, chapter=context.chapter, block=context.block
            )
            parsed_by_block[block_key] = parsed
        span = _quote_span(parsed, context.quote)
        following: list[Candidate] = []
        preceding: list[Candidate] = []
        cue: AttributionCue | None = None
        if span is not None:
            following, preceding, cue = _tag_candidates(context, parsed, span, nlp=nlp)

        speaker = UNKNOWN_SPEAKER
        confidence = CONFIDENCE_LOW
        rule = RULE_UNKNOWN
        gender = GENDER_UNKNOWN

        explicit = _explicit_tag(following, preceding)
        if explicit is not None:
            speaker, confidence, rule, gender = (
                explicit.surface,
                CONFIDENCE_HIGH,
                RULE_EXPLICIT,
                explicit.gender,
            )
        else:
            pronoun = _pronoun_tag(following, preceding)
            kin = pronoun is not None and relation_gender(pronoun[0].surface) != GENDER_UNKNOWN
            resolved = (
                _resolve_pronoun(
                    pronoun[1],
                    history,
                    skip_latest=kin
                    and pronoun[0].surface.split()[0].casefold()
                    == ("his" if pronoun[1] == GENDER_MALE else "her"),
                    block_start=block_start,
                )
                if pronoun is not None
                else None
            )
            if resolved is not None:
                speaker, confidence, rule, gender = (
                    resolved.speaker,
                    # History holds no kinship: a kin match is only a guess.
                    CONFIDENCE_LOW if kin else CONFIDENCE_MEDIUM,
                    RULE_PRONOUN,
                    pronoun[1] if pronoun is not None else GENDER_UNKNOWN,
                )
            elif pronoun is not None:
                # A gendered tag that resolves to nobody never falls through to
                # a speaker of the other gender: unknown, voiced by the tag's
                # gender below (CA9-2 review).
                pass
            elif (
                len(history) >= 2
                and not context.continued
                and _is_dialogue_only(parsed)
                and prev_context is not None
                and context.block == prev_context.block + 1
                and prev_parsed is not None
                and prev_context.book == context.book
                and prev_context.chapter == context.chapter
                and (
                    _is_dialogue_only(prev_parsed)
                    or history[-1].rule in (RULE_EXPLICIT, RULE_PRONOUN)
                )
                and history[-1].speaker != UNKNOWN_SPEAKER
                and history[-2].speaker != UNKNOWN_SPEAKER
                and normalize_name(history[-1].speaker) != normalize_name(history[-2].speaker)
            ):
                other = history[-2]
                speaker, confidence, rule, gender = (
                    other.speaker,
                    CONFIDENCE_MEDIUM,
                    RULE_ALTERNATION,
                    other.gender,
                )
            elif (
                context.continued
                and history
                and prev_context is not None
                and prev_context.book == context.book
                and prev_context.chapter == context.chapter
            ):
                previous = history[-1]
                speaker, confidence, rule, gender = (
                    previous.speaker,
                    previous.confidence,
                    RULE_CONTINUATION,
                    previous.gender,
                )
            elif history:
                previous = history[-1]
                beat = _beat_gender(parsed, span) if span is not None else GENDER_UNKNOWN
                if beat != GENDER_UNKNOWN and previous.gender != beat:
                    # A he/she beat contradicts (or cannot confirm) the stale
                    # speaker: take the latest speaker of that gender, else a
                    # default voice of that gender.
                    match = _resolve_pronoun(beat, history)
                    if match is not None:
                        previous = match
                    elif previous.gender != GENDER_UNKNOWN:
                        previous = _HistoryEntry(
                            UNKNOWN_SPEAKER, beat, CONFIDENCE_LOW, RULE_UNKNOWN
                        )
                speaker, confidence, rule, gender = (
                    previous.speaker,
                    CONFIDENCE_LOW,
                    RULE_FALLBACK,
                    previous.gender,
                )

        out_gender = gender
        if rule == RULE_UNKNOWN:
            # No speaker found, but a "he"/"she"/"his lady" tag still fixes
            # this line's generic voice. History keeps the unknown gender so
            # continuation and fallback lines do not inherit one tag's gender.
            tagged = _pronoun_tag(following, preceding)
            if tagged is not None:
                out_gender = tagged[1]

        history.append(
            _HistoryEntry(speaker=speaker, gender=gender, confidence=confidence, rule=rule)
        )
        attributions.append(
            Attribution(
                book=context.book,
                chapter=context.chapter,
                block=context.block,
                quote=context.quote,
                speaker=speaker,
                confidence=confidence,
                rule=rule,
                gender=out_gender,
                cue=cue,
            )
        )
        prev_context = context
        prev_parsed = parsed

    return attributions
