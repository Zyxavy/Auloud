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

"""MV4: attribution rules and confidence (``text/attribution.py``).

Each plan rule in isolation over synthetic paragraphs: explicit tags on
both sides (plus the following-first tie-break, inner-quote subjects, and
the person-entity down-weight), pronoun resolution (nearest match, gender
mismatch rejection, unknown-hint acceptance, no-history fallback),
alternation runs (pair completion, sustain, run breaks), continuation
chains (multi-block inherit, confidence inherit, cross-chapter break), and
fallback/unknown. Confidence levels are pinned on every case.
"""

from __future__ import annotations

from text.attribution import (
    RULE_ALTERNATION,
    RULE_CONTINUATION,
    RULE_EXPLICIT,
    RULE_FALLBACK,
    RULE_PRONOUN,
    RULE_UNKNOWN,
    Attribution,
    attribute_quotes,
)
from text.speakers import QuoteContext


def _ctx(
    block: int,
    quote: int,
    block_text: str,
    *,
    chapter: int = 1,
    book: str = "test-book",
    continued: bool = False,
    prev_text: str = "",
) -> QuoteContext:
    return QuoteContext(
        chapter=chapter,
        block=block,
        quote=quote,
        excerpt="x",
        book=book,
        block_text=block_text,
        prev_text=prev_text,
        next_text="",
        full_quote="x",
        continued=continued,
    )


def _run(*contexts: QuoteContext) -> list[Attribution]:
    return attribute_quotes(list(contexts))


# ---------------------------------------------------------------------------
# Rule 1: explicit tag adjacent to the quote, either side (high)
# ---------------------------------------------------------------------------


def test_explicit_tag_after_quote_is_high() -> None:
    (att,) = _run(_ctx(8, 1, '"We should leave," Alice said.'))
    assert (att.speaker, att.confidence, att.rule) == ("Alice", "high", RULE_EXPLICIT)
    assert att.key == ("test-book", 1, 8, 1)


def test_explicit_tag_before_quote_is_high() -> None:
    (att,) = _run(_ctx(8, 1, 'Alice said, "We should leave."'))
    assert (att.speaker, att.confidence, att.rule) == ("Alice", "high", RULE_EXPLICIT)


def test_relational_tag_never_takes_the_possessor_gender() -> None:
    """CA9-1: 'said his lady' is female, so a gendered default voice is too."""
    (lady,) = _run(_ctx(8, 1, '"My dear," said his lady. He nodded.'))
    assert (lady.speaker, lady.rule) == ("unknown", RULE_UNKNOWN)
    (father,) = _run(_ctx(9, 1, '"Come," said her father. She nodded.'))
    assert (father.speaker, father.rule, father.gender) == ("unknown", RULE_UNKNOWN, "male")
    (miss,) = _run(_ctx(10, 1, '"No," said Miss Lucas. He nodded.'))
    assert miss.gender == "female"


def test_unresolved_tag_gender_does_not_leak_to_later_lines() -> None:
    """CA9-1: only the tagged line takes the tag's gender, not its followers."""
    tagged, plain = _run(
        _ctx(1, 1, '"A," said her father.'),
        _ctx(2, 1, '"B."'),
    )
    assert tagged.gender == "male"
    assert plain.gender == "unknown"


def test_relational_tag_resolves_like_a_gendered_pronoun() -> None:
    """CA9-1: 'said his lady' names nobody; take the latest female speaker."""
    bob, alice, lady, father = _run(
        _ctx(1, 1, '"A," Bob said.'),
        _ctx(2, 1, '"B," Alice said.'),
        _ctx(3, 1, '"C," said his lady.'),
        _ctx(4, 1, '"D," said her father.'),
    )
    # CA9-2 review: history holds no kinship, so a kin match is only a guess (low).
    assert (lady.speaker, lady.rule, lady.confidence) == ("Alice", RULE_PRONOUN, "low")
    assert (father.speaker, father.rule, father.gender) == ("Bob", RULE_PRONOUN, "male")


def test_two_quotes_take_their_own_following_tag() -> None:
    first, second = _run(
        _ctx(8, 1, '"A," Alice said. "B," Robert said.'),
        _ctx(8, 2, '"A," Alice said. "B," Robert said.'),
    )
    assert (first.speaker, first.rule) == ("Alice", RULE_EXPLICIT)
    assert (second.speaker, second.rule) == ("Robert", RULE_EXPLICIT)
    assert first.confidence == second.confidence == "high"


def test_inner_quote_verb_subject_never_beats_the_tag() -> None:
    # MV3 leaves inner subjects in ("Alice said" here); the scoped re-parse
    # never looks inside the quote, so whole-block parsing would wrongly
    # pick Alice at high while the tag resolves to Robert at medium.
    _first, second = _run(
        _ctx(7, 1, '"Hello," Robert said.'),
        _ctx(8, 1, '"Alice said she would come," he whispered.'),
    )
    assert (second.speaker, second.confidence, second.rule) == (
        "Robert",
        "medium",
        RULE_PRONOUN,
    )


def test_person_entity_listener_never_beats_the_tag_subject() -> None:
    # "Bob" is emitted by MV3 for discovery but must not win attribution.
    (att,) = _run(_ctx(8, 1, '"Hi," Alice whispered softly to Bob.'))
    assert (att.speaker, att.confidence, att.rule) == ("Alice", "high", RULE_EXPLICIT)


def test_first_person_tag_falls_through_to_unknown() -> None:
    # "I said" is a pronoun tag but not he/she: MV5 first_person owns it.
    (att,) = _run(_ctx(8, 1, '"I am here," I said.'))
    assert (att.speaker, att.confidence, att.rule) == ("unknown", "low", RULE_UNKNOWN)


# ---------------------------------------------------------------------------
# Rule 2: pronoun tag resolved to the most recent matching speaker (medium)
# ---------------------------------------------------------------------------


def test_pronoun_resolves_to_matching_speaker() -> None:
    first, second = _run(
        _ctx(8, 1, '"Hello," Robert said.'),
        _ctx(9, 1, '"Hi," he said.'),
    )
    assert (first.speaker, first.rule) == ("Robert", RULE_EXPLICIT)
    assert (second.speaker, second.confidence, second.rule) == ("Robert", "medium", RULE_PRONOUN)


def test_pronoun_prefers_most_recent_gender_match() -> None:
    *_, third = _run(
        _ctx(8, 1, '"Hello," Robert said.'),
        _ctx(9, 1, '"Hi," Alice said.'),
        _ctx(10, 1, '"Hey," she said.'),
    )
    assert (third.speaker, third.confidence, third.rule) == ("Alice", "medium", RULE_PRONOUN)


def test_pronoun_gender_mismatch_rejects_and_falls_back() -> None:
    # "he" cannot be Alice (known female): no pronoun hit. CA9-2: the stale
    # Alice is not kept; the speaker is unknown with a male default voice.
    *_, second = _run(
        _ctx(8, 1, '"Hello," Alice said.'),
        _ctx(9, 1, '"Hi," he said.'),
    )
    assert (second.speaker, second.confidence, second.rule) == ("unknown", "low", RULE_UNKNOWN)
    assert second.gender == "male"


def test_pronoun_accepts_unknown_gender_speaker() -> None:
    # Bob has no gender hint (not in the name lists): agreement is vacuous.
    *_, second = _run(
        _ctx(8, 1, '"Hello," Bob said.'),
        _ctx(9, 1, '"Hi," he said.'),
    )
    assert (second.speaker, second.confidence, second.rule) == ("Bob", "medium", RULE_PRONOUN)


def test_pronoun_without_history_is_unknown() -> None:
    (att,) = _run(_ctx(9, 1, '"Hi," he said.'))
    assert (att.speaker, att.confidence, att.rule) == ("unknown", "low", RULE_UNKNOWN)


# ---------------------------------------------------------------------------
# Rule 3: alternation in dialogue-only runs between two known speakers
# ---------------------------------------------------------------------------


def test_alternation_starts_after_an_explicit_pair_and_sustains() -> None:
    first, second, third, fourth = _run(
        _ctx(1, 1, '"Hello," Alice said.'),
        _ctx(2, 1, '"Hi," Robert said.'),
        _ctx(3, 1, '"How are you?"'),
        _ctx(4, 1, '"Fine, thanks."'),
    )
    assert (first.rule, second.rule) == (RULE_EXPLICIT, RULE_EXPLICIT)
    assert (third.speaker, third.confidence, third.rule) == ("Alice", "medium", RULE_ALTERNATION)
    assert (fourth.speaker, fourth.confidence, fourth.rule) == (
        "Robert",
        "medium",
        RULE_ALTERNATION,
    )


def test_open_quote_does_not_switch_to_the_other_speaker() -> None:
    *_, third = _run(
        _ctx(1, 1, '"Hello," Alice said.'),
        _ctx(2, 1, 'Robert said, "Listen.'),
        _ctx(3, 1, '"There is more."', continued=True),
    )
    assert (third.speaker, third.rule) == ("Robert", RULE_CONTINUATION)


def test_intervening_narration_breaks_alternation() -> None:
    *_, third = _run(
        _ctx(1, 1, '"Hello," Alice said.'),
        _ctx(2, 1, '"Hi," Robert said.'),
        _ctx(4, 1, '"Goodbye."'),
    )
    assert (third.speaker, third.confidence) == ("Robert", "low")


def test_paragraph_ending_in_a_speech_tag_introduces_the_next_quote() -> None:
    *_, third = _run(
        _ctx(1, 1, '"Hello," Alice said.'),
        _ctx(2, 1, '"Hi," Robert said.'),
        _ctx(4, 1, '"Goodbye."', prev_text="Alice turned away. Mr. Darcy replied firmly\u2014"),
    )
    assert (third.speaker, third.rule) == ("Mr. Darcy", RULE_EXPLICIT)


def test_paragraph_ending_in_a_name_is_not_a_speech_tag() -> None:
    (first,) = _run(_ctx(2, 1, '"Hello."', prev_text="A letter for Mr. Darcy:"))
    assert first.speaker == "unknown"


def test_separate_lead_in_does_not_guess_from_a_pronoun_or_a_listener() -> None:
    (first,) = _run(_ctx(2, 1, '"Hello."', prev_text="She turned to Mr. Darcy and said:"))
    assert first.speaker == "unknown"


def test_alternation_needs_two_distinct_known_speakers() -> None:
    # Same speaker twice: no alternation signal, fallback keeps Alice at low.
    *_, third = _run(
        _ctx(1, 1, '"Hello," Alice said.'),
        _ctx(2, 1, '"Again," Alice said.'),
        _ctx(3, 1, '"Bare."'),
    )
    assert (third.speaker, third.confidence, third.rule) == ("Alice", "low", RULE_FALLBACK)


def test_action_beat_breaks_the_run_into_fallback() -> None:
    # The "Hmm." quote has a preceding narration beat: its block is not
    # dialogue-only and its rule is fallback, so the next bare quote must
    # not alternate either (prev rule is fallback, prev block not bare).
    *_, beat, bare = _run(
        _ctx(1, 1, '"Hello," Alice said.'),
        _ctx(2, 1, '"Hi," Robert said.'),
        _ctx(3, 1, 'He left. "Hmm."'),
        _ctx(4, 1, '"Oh."'),
    )
    assert (beat.speaker, beat.rule) == ("Robert", RULE_FALLBACK)
    assert (bare.speaker, bare.confidence, bare.rule) == ("Robert", "low", RULE_FALLBACK)


# ---------------------------------------------------------------------------
# Rule 4: continuation of a multi-paragraph quote keeps its speaker
# ---------------------------------------------------------------------------


def test_continuation_inherits_speaker_and_confidence() -> None:
    head, link = _run(
        _ctx(1, 1, '"First part," Alice said.'),
        _ctx(2, 1, '"second part."', continued=True),
    )
    assert (head.speaker, head.confidence, head.rule) == ("Alice", "high", RULE_EXPLICIT)
    assert (link.speaker, link.confidence, link.rule) == ("Alice", "high", RULE_CONTINUATION)


def test_continuation_chain_links_block_to_block() -> None:
    *_, second, third = _run(
        _ctx(1, 1, '"First part," Alice said.'),
        _ctx(2, 1, '"second part,"', continued=True),
        _ctx(3, 1, '"third part."', continued=True),
    )
    assert (second.speaker, second.rule) == ("Alice", RULE_CONTINUATION)
    assert (third.speaker, third.rule) == ("Alice", RULE_CONTINUATION)


def test_continuation_inherits_low_confidence_honestly() -> None:
    # The head was a fallback guess; the link repeats it at low, not high.
    *_, link = _run(
        _ctx(1, 1, '"Hello," Alice said.'),
        _ctx(2, 1, '"Bare."'),
        _ctx(3, 1, '"More."', continued=True),
    )
    assert link.rule == RULE_CONTINUATION
    assert (link.speaker, link.confidence) == ("Alice", "low")


def test_continuation_does_not_cross_chapters() -> None:
    *_, other_chapter = _run(
        _ctx(1, 1, '"Hello," Alice said.'),
        _ctx(2, 1, '"More."', chapter=2, continued=True),
    )
    assert (other_chapter.speaker, other_chapter.confidence, other_chapter.rule) == (
        "unknown",
        "low",
        RULE_UNKNOWN,
    )


def test_history_does_not_cross_chapters() -> None:
    """CA9-2: a new chapter starts a new scene, so no stale speaker is kept."""
    _, pronoun, bare = _run(
        _ctx(1, 1, '"Hello," Bob said.'),
        _ctx(1, 1, '"Come," said he.', chapter=2),
        _ctx(2, 1, '"Oh."', chapter=2),
    )
    assert (pronoun.speaker, pronoun.rule, pronoun.gender) == ("unknown", RULE_UNKNOWN, "male")
    assert bare.speaker == "unknown"


def test_pronoun_prefers_a_known_gender_over_an_unknown_one() -> None:
    *_, third = _run(
        _ctx(1, 1, '"A," Alice said.'),
        _ctx(2, 1, '"B," Bingley said.'),
        _ctx(3, 1, '"C," said she.'),
    )
    assert (third.speaker, third.rule) == ("Alice", RULE_PRONOUN)


def test_kin_tag_is_not_the_possessor() -> None:
    """CA9-2: 'cried her mother' after a daughter speaks is another woman."""
    *_, mother = _run(
        _ctx(1, 1, '"A," Alice said.'),
        _ctx(2, 1, '"B," Bob said.'),
        _ctx(3, 1, '"C," replied Kitty.'),
        _ctx(4, 1, '"D," cried her mother.'),
    )
    assert (mother.speaker, mother.rule) == ("Alice", RULE_PRONOUN)


def test_fallback_beat_pronoun_of_the_other_gender_picks_that_speaker() -> None:
    *_, beat = _run(
        _ctx(1, 1, '"A," Alice said.'),
        _ctx(2, 1, '"B," Robert said.'),
        _ctx(3, 1, '"C," as she entered the room, "D."'),
    )
    assert (beat.speaker, beat.confidence, beat.rule) == ("Alice", "low", RULE_FALLBACK)


def test_fallback_beat_pronoun_without_a_match_is_a_default_voice() -> None:
    *_, beat = _run(
        _ctx(1, 1, '"A," Robert said.'),
        _ctx(2, 1, '"C," as she entered the room, "D."'),
    )
    assert (beat.speaker, beat.rule, beat.gender) == ("unknown", RULE_FALLBACK, "female")


def test_titled_mention_never_beats_a_pronoun_tag() -> None:
    """CA9-2: in 'she said to Mr. Darcy' the tag is 'she'; Mr. Darcy is the listener."""
    _, tagged = _run(
        _ctx(1, 1, '"Hi," Alice said.'),
        _ctx(2, 1, '"Fine," she said to Mr. Darcy.'),
    )
    assert (tagged.speaker, tagged.confidence, tagged.rule) == ("Alice", "medium", RULE_PRONOUN)


def test_pronoun_prefers_the_speaker_tagged_earlier_in_its_block() -> None:
    """CA9-2: in '"A," the orator began. ... "C," he added.' he is the orator."""
    *_, went_on = _run(
        _ctx(1, 1, '"Hi," Mr. Brown said.'),
        _ctx(2, 1, '"A," the orator began. "But she is a lady!" The room laughed. "C," he added.'),
        _ctx(2, 2, '"A," the orator began. "But she is a lady!" The room laughed. "C," he added.'),
        _ctx(2, 3, '"A," the orator began. "But she is a lady!" The room laughed. "C," he added.'),
    )
    assert (went_on.speaker, went_on.rule) == ("the orator", RULE_PRONOUN)


def test_unresolved_gendered_tag_never_takes_the_other_gender() -> None:
    """CA9-2 review: 'said his wife' after Mr. Bennet is a female default, not him."""
    _, wife = _run(
        _ctx(1, 1, '"Well," said Mr. Bennet.'),
        _ctx(2, 1, '"Nonsense," said his wife.'),
    )
    assert (wife.speaker, wife.gender) == ("unknown", "female")
    _, he = _run(
        _ctx(1, 1, '"Well," said Mrs. Bennet.'),
        _ctx(2, 1, '"Come, Darcy," said he.'),
    )
    assert (he.speaker, he.gender) == ("unknown", "male")


def test_quotes_sharing_one_kin_tag_share_one_speaker() -> None:
    """CA9-2 review: both halves around 'cried her mother' are one speaker."""
    *_, first, second = _run(
        _ctx(1, 1, '"A," said Mrs. Long.'),
        _ctx(2, 1, '"B," replied Kitty.'),
        _ctx(3, 1, '"Aye, so it is," cried her mother, "and she will not know him."'),
        _ctx(3, 2, '"Aye, so it is," cried her mother, "and she will not know him."'),
    )
    assert first.speaker == "Mrs. Long"
    assert (second.speaker, second.rule) == (first.speaker, first.rule)


def test_inverted_tag_beats_the_stale_speaker() -> None:
    _, tagged = _run(
        _ctx(1, 1, '"Hi," Alice said.'),
        _ctx(2, 1, '"Nonsense," replied Kitty, "all of it."'),
    )
    assert (tagged.speaker, tagged.confidence, tagged.rule) == ("Kitty", "high", RULE_EXPLICIT)


# ---------------------------------------------------------------------------
# Rule 5: fallback to the previous dialogue speaker, else unknown (low)
# ---------------------------------------------------------------------------


def test_first_bare_quote_is_unknown_low() -> None:
    (att,) = _run(_ctx(3, 1, '"Hello."'))
    assert (att.speaker, att.confidence, att.rule) == ("unknown", "low", RULE_UNKNOWN)


def test_fallback_repeats_previous_speaker_at_low() -> None:
    *_, bare = _run(
        _ctx(1, 1, '"Hi," Alice said.'),
        _ctx(2, 1, '"Oh."'),
    )
    assert (bare.speaker, bare.confidence, bare.rule) == ("Alice", "low", RULE_FALLBACK)


def test_quoteless_block_text_is_unknown() -> None:
    (att,) = _run(_ctx(3, 1, "He left the room."))
    assert (att.speaker, att.confidence, att.rule) == ("unknown", "low", RULE_UNKNOWN)
