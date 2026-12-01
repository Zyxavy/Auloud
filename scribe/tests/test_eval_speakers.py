# Auloud Scribe turns ebooks into multi-voice audiobooks (PC tool).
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

"""CP1: the speaker gold set loads and validates; the eval harness scores.

The real gold file holds 107 hand-verified C&P lines (Part I chapters 1-2,
book ``crime-and-punishment``): count, unique ``(book, chapter, block,
quote)`` keys, and the generics convention for unattributable lines (D-040).
Excerpts are full quote texts (documentary; the anchor is the key), so no
length cap is asserted. Synthetic gold (2-3 lines plus a fake predictor)
proves ``evaluate`` gets overall and by-level accuracy right, including the
uncertain-line exclusion. MV2 adds the ``book``/``source`` label (old files
without it still load as ``""``), the predictor-context text fields (all
defaulted), and documents canonical-name exact matching.
"""

from __future__ import annotations

from collections.abc import Callable
from pathlib import Path

import pytest
import yaml

from dev.eval_speakers import (
    GoldEntry,
    GoldError,
    QuoteContext,
    evaluate,
    format_result,
    gold_fingerprint,
    load_gold_entries,
    predict,
    predict_baseline,
    validate_raw_entries,
)

GOLD_DIR = Path(__file__).resolve().parents[2] / "spec" / "fixtures" / "speakers-gold"


def _gold_dict(
    chapter: int = 1,
    block: int = 8,
    quote: int = 1,
    excerpt: str = "some words",
    speaker: str = "Raskolnikov",
    uncertain: bool = False,
    book: str = "",
    surface: str = "",
) -> dict[str, object]:
    entry: dict[str, object] = {
        "chapter": chapter,
        "block": block,
        "quote": quote,
        "excerpt": excerpt,
        "speaker": speaker,
    }
    if uncertain:
        entry["uncertain"] = True
    if book:
        entry["book"] = book
    if surface:
        entry["surface"] = surface
    return entry


def _write_gold(tmp_path: Path, name: str, entries: list[dict[str, object]]) -> Path:
    path = tmp_path / name
    path.write_text(yaml.safe_dump(entries, allow_unicode=True), encoding="utf-8")
    return path


def test_real_gold_loads_with_verified_lines() -> None:
    all_entries, file_count = load_gold_entries(GOLD_DIR)
    assert file_count == 2
    assert len({e.key for e in all_entries}) == len(all_entries)  # anchored, unique, never on sid
    pp = [e for e in all_entries if e.book == "pride-and-prejudice"]
    assert len(pp) == 174  # CA7: every quote of chapters 1-6
    assert {e.chapter for e in pp} == set(range(1, 7))
    entries = [e for e in all_entries if e.book == "crime-and-punishment"]
    assert len(entries) == 105  # CA3: 2 merged song halves dropped (README)
    assert [e.key for e in entries] == sorted(e.key for e in entries)
    assert all(not e.uncertain for e in entries)
    assert len(entries) + len(pp) == len(all_entries)
    assert {e.chapter for e in entries} == {2, 3}  # Standard Ebooks numbering
    # D-040: unattributable lines keep the rendered generics.
    assert {"default_female", "default_male"} <= {e.speaker for e in entries}
    thought = next(e for e in entries if e.key == ("crime-and-punishment", 2, 8, 1))
    assert thought.speaker == "default_female"


def test_gold_excerpts_are_non_empty() -> None:
    entries, _ = load_gold_entries(GOLD_DIR)
    for entry in entries:
        assert entry.excerpt.strip()  # validated non-empty; full texts, no length cap


def test_validate_rejects_missing_key() -> None:
    bad = _gold_dict()
    del bad["speaker"]
    with pytest.raises(GoldError, match="speaker"):
        validate_raw_entries([bad], "test.yaml")


def test_validate_rejects_duplicate_quote_key() -> None:
    with pytest.raises(GoldError, match="duplicate quote key"):
        validate_raw_entries([_gold_dict(), _gold_dict()], "test.yaml")


def test_validate_rejects_non_bool_uncertain() -> None:
    bad = _gold_dict()
    bad["uncertain"] = "yes"
    with pytest.raises(GoldError, match="uncertain"):
        validate_raw_entries([bad], "test.yaml")


def test_validate_rejects_empty_speaker_and_zero_chapter() -> None:
    with pytest.raises(GoldError, match="speaker"):
        validate_raw_entries([_gold_dict(speaker="  ")], "test.yaml")
    with pytest.raises(GoldError, match="chapter"):
        validate_raw_entries([_gold_dict(chapter=0)], "test.yaml")


def test_validate_rejects_unknown_key() -> None:
    extra = _gold_dict()
    extra["chapterr"] = 1
    with pytest.raises(GoldError, match="unknown key"):
        validate_raw_entries([extra], "test.yaml")


def test_load_rejects_duplicate_key_across_files(tmp_path: Path) -> None:
    _write_gold(tmp_path, "a.yaml", [_gold_dict()])
    _write_gold(tmp_path, "b.yaml", [_gold_dict()])
    with pytest.raises(GoldError, match="duplicate quote key"):
        load_gold_entries(tmp_path)


def test_load_rejects_missing_dir_and_empty_dir(tmp_path: Path) -> None:
    with pytest.raises(GoldError, match="not found"):
        load_gold_entries(tmp_path / "nope")
    with pytest.raises(GoldError, match="no gold YAML"):
        load_gold_entries(tmp_path)


def test_baseline_predictor_is_unknown_low() -> None:
    context = QuoteContext(chapter=1, block=8, quote=1, excerpt="x")
    assert context.book == ""
    assert context.block_text == "" and context.prev_text == ""
    assert context.next_text == "" and context.full_quote == ""
    assert predict_baseline(context) == ("unknown", "low")
    assert predict(context) == ("unknown", "low")


def test_context_from_gold_carries_book() -> None:
    entry = GoldEntry(
        chapter=1, block=8, quote=1, excerpt="x", speaker="Raskolnikov", book="crime-and-punishment"
    )
    context = QuoteContext.from_gold(entry)
    assert context.book == "crime-and-punishment"
    assert context.block_text == ""  # MV3/MV4 fill the text fields


def _fake_predictor(
    mapping: dict[tuple[str, int, int, int], tuple[str, str]],
) -> Callable[[QuoteContext], tuple[str, str]]:
    def _predict(context: QuoteContext) -> tuple[str, str]:
        return mapping[(context.book, context.chapter, context.block, context.quote)]

    return _predict


def test_evaluate_overall_and_by_level_accuracy() -> None:
    entries = [
        GoldEntry(chapter=1, block=1, quote=1, excerpt="a", speaker="Ana"),
        GoldEntry(chapter=1, block=1, quote=2, excerpt="b", speaker="Marcus"),
        GoldEntry(chapter=1, block=2, quote=1, excerpt="c", speaker="Ana"),
    ]
    predictor = _fake_predictor(
        {
            ("", 1, 1, 1): ("Ana", "high"),  # right, high
            ("", 1, 1, 2): ("Ana", "high"),  # wrong, high
            ("", 1, 2, 1): ("ana", "low"),  # right (casefold), low
        }
    )
    result = evaluate(entries, predictor)
    assert (result.total, result.certain, result.uncertain) == (3, 3, 0)
    assert result.correct == 2
    assert result.accuracy == pytest.approx(2 / 3)
    assert result.by_level["high"] == (1, 2)
    assert result.by_level["low"] == (1, 1)


def test_evaluate_excludes_uncertain_lines() -> None:
    entries = [
        GoldEntry(chapter=1, block=1, quote=1, excerpt="a", speaker="Ana"),
        GoldEntry(chapter=1, block=1, quote=2, excerpt="b", speaker="???", uncertain=True),
    ]
    predictor = _fake_predictor({("", 1, 1, 1): ("Ana", "low"), ("", 1, 1, 2): ("nobody", "low")})
    result = evaluate(entries, predictor)
    assert result.certain == 1 and result.uncertain == 1
    assert result.correct == 1 and result.accuracy == pytest.approx(1.0)
    assert result.by_level["low"] == (1, 1)  # the uncertain miss never scores
    assert result.uncertain_agree == 0


def test_evaluate_empty_certain_gives_none_accuracy() -> None:
    entries = [GoldEntry(chapter=1, block=1, quote=1, excerpt="a", speaker="???", uncertain=True)]
    result = evaluate(entries, _fake_predictor({("", 1, 1, 1): ("???", "high")}))
    assert result.accuracy is None
    assert result.uncertain_agree == 1
    report = format_result(result, predictor_name="fake", file_count=1)
    assert "n/a" in report


def test_evaluate_default_uses_rebound_predictor(monkeypatch: pytest.MonkeyPatch) -> None:
    import dev.eval_speakers as eval_mod

    entries = [GoldEntry(chapter=1, block=1, quote=1, excerpt="a", speaker="Ana")]

    def _custom(context: QuoteContext) -> tuple[str, str]:
        _ = context
        return ("Ana", "high")

    monkeypatch.setattr(eval_mod, "predict", _custom)
    result = eval_mod.evaluate(entries)
    assert result.correct == 1
    assert result.accuracy == pytest.approx(1.0)
    assert result.by_level["high"] == (1, 1)


# ---------------------------------------------------------------------------
# MV2: book/source labels and canonical-name matching
# ---------------------------------------------------------------------------


def test_book_defaults_empty_for_old_files() -> None:
    entries = validate_raw_entries([_gold_dict()], "old.yaml")
    assert entries[0].book == ""
    assert entries[0].key == ("", 1, 8, 1)


def test_book_accepted_and_in_key() -> None:
    entries = validate_raw_entries([_gold_dict(book="crime-and-punishment")], "new.yaml")
    assert entries[0].book == "crime-and-punishment"
    assert entries[0].key == ("crime-and-punishment", 1, 8, 1)


def test_source_alias_accepted() -> None:
    raw = _gold_dict()
    raw["source"] = "crime-and-punishment"
    entries = validate_raw_entries([raw], "alias.yaml")
    assert entries[0].book == "crime-and-punishment"


def test_book_and_source_must_agree() -> None:
    raw = _gold_dict(book="crime-and-punishment")
    raw["source"] = "other-book"
    with pytest.raises(GoldError, match="disagree"):
        validate_raw_entries([raw], "clash.yaml")


def test_book_rejects_empty_and_non_string() -> None:
    with pytest.raises(GoldError, match="book"):
        validate_raw_entries([_gold_dict(book="  ")], "empty.yaml")
    bad = _gold_dict()
    bad["book"] = 7
    with pytest.raises(GoldError, match="book"):
        validate_raw_entries([bad], "type.yaml")


def test_duplicate_key_includes_book() -> None:
    with pytest.raises(GoldError, match="duplicate quote key"):
        validate_raw_entries([_gold_dict(book="b"), _gold_dict(book="b")], "dup.yaml")
    # Same chapter/block/quote in different books is fine.
    entries = validate_raw_entries([_gold_dict(book="a"), _gold_dict(book="b")], "ok.yaml")
    assert [e.key for e in entries] == [("a", 1, 8, 1), ("b", 1, 8, 1)]


def test_load_rejects_duplicate_book_key_across_files(tmp_path: Path) -> None:
    _write_gold(tmp_path, "a.yaml", [_gold_dict(book="b")])
    _write_gold(tmp_path, "b.yaml", [_gold_dict(book="b")])
    with pytest.raises(GoldError, match="duplicate quote key"):
        load_gold_entries(tmp_path)


def test_canonical_match_has_no_alias_matching() -> None:
    entries = [GoldEntry(chapter=1, block=1, quote=1, excerpt="a", speaker="Raskolnikov")]
    # Case and surrounding space are fine; a different name is simply wrong.
    assert (
        evaluate(entries, _fake_predictor({("", 1, 1, 1): ("raskolnikov ", "high")})).correct == 1
    )
    assert evaluate(entries, _fake_predictor({("", 1, 1, 1): ("the student", "high")})).correct == 0
    assert (
        evaluate(entries, _fake_predictor({("", 1, 1, 1): ("Raskolnikovs", "high")})).correct == 0
    )


# ---------------------------------------------------------------------------
# MV4: surface field, alias-aware scoring, by-rule table
# ---------------------------------------------------------------------------


def test_surface_accepted_and_in_key_validation() -> None:
    raw = _gold_dict(book="crime-and-punishment")
    raw["surface"] = "he"
    entries = validate_raw_entries([raw], "surface.yaml")
    assert entries[0].surface == "he"
    assert entries[0].key == ("crime-and-punishment", 1, 8, 1)


def test_surface_rejects_empty_and_non_string() -> None:
    with pytest.raises(GoldError, match="surface"):
        validate_raw_entries([_gold_dict(surface="  ")], "empty.yaml")
    bad = _gold_dict()
    bad["surface"] = 7
    with pytest.raises(GoldError, match="surface"):
        validate_raw_entries([bad], "type.yaml")


def test_surface_scoring_strict_vs_alias_aware() -> None:
    entries = [
        GoldEntry(chapter=1, block=8, quote=1, excerpt="a", speaker="Raskolnikov", surface="he"),
        GoldEntry(chapter=1, block=8, quote=2, excerpt="b", speaker="Raskolnikov", surface=""),
    ]
    predictor = _fake_predictor({("", 1, 8, 1): ("he", "low"), ("", 1, 8, 2): ("he", "low")})
    strict = evaluate(entries, predictor)
    assert strict.correct == 0  # the surface alone never scores in strict mode
    aware = evaluate(entries, predictor, alias_aware=True)
    assert aware.correct == 1  # only the entry carrying the surface scores
    assert aware.by_level["low"] == (1, 2)


def test_wrong_canonical_rejected_in_both_modes() -> None:
    entries = [
        GoldEntry(chapter=1, block=8, quote=1, excerpt="a", speaker="Raskolnikov", surface="he")
    ]
    predictor = _fake_predictor({("", 1, 8, 1): ("Svidrigailov", "high")})
    assert evaluate(entries, predictor).correct == 0
    assert evaluate(entries, predictor, alias_aware=True).correct == 0


def test_canonical_still_scores_in_alias_aware_mode() -> None:
    entries = [
        GoldEntry(chapter=1, block=8, quote=1, excerpt="a", speaker="Raskolnikov", surface="he")
    ]
    predictor = _fake_predictor({("", 1, 8, 1): ("Raskolnikov", "high")})
    assert evaluate(entries, predictor, alias_aware=True).correct == 1


def test_three_tuple_predictor_feeds_the_by_rule_table() -> None:
    entries = [
        GoldEntry(chapter=1, block=1, quote=1, excerpt="a", speaker="Ana"),
        GoldEntry(chapter=1, block=1, quote=2, excerpt="b", speaker="Marcus"),
    ]

    def _predict(context: QuoteContext) -> tuple[str, str, str]:
        if context.quote == 1:
            return ("Ana", "high", "explicit")
        return ("Ana", "low", "fallback")

    result = evaluate(entries, _predict)
    assert result.correct == 1
    assert result.by_rule["explicit"] == (1, 1)
    assert result.by_rule["fallback"] == (0, 1)
    report = format_result(result, predictor_name="fake", file_count=1)
    assert "by attribution rule (certain lines):" in report
    assert "explicit: 1/1 = 100.0%" in report
    assert "fallback: 0/1 = 0.0%" in report


def test_two_tuple_predictor_has_no_by_rule_section() -> None:
    entries = [GoldEntry(chapter=1, block=1, quote=1, excerpt="a", speaker="Ana")]
    result = evaluate(entries, _fake_predictor({("", 1, 1, 1): ("Ana", "high")}))
    assert result.by_rule == {}
    report = format_result(result, predictor_name="fake", file_count=1)
    assert "by attribution rule" not in report


# ---------------------------------------------------------------------------
# mv4-real: MV4 rules over real contexts rebuilt from script.json
# ---------------------------------------------------------------------------


def _tiny_script() -> dict:
    """One chapter, one tagged quote: real texts name Alice explicitly."""

    def _sent(sid: int, text: str, **extra: object) -> dict:
        base: dict[str, object] = {
            "sid": sid,
            "speaker": "narrator",
            "start_ms": 0,
            "end_ms": 0,
            "text": text,
            "kind": "narration",
            "confidence": "high",
            "quote": None,
            "split_pair": None,
        }
        base.update(extra)
        return base

    return {
        "chapters": [
            {
                "spec_version": "1.0",
                "chapter": 1,
                "title": "One",
                "duration_ms": 0,
                "blocks": [
                    {
                        "id": 5,
                        "type": "para",
                        "sentences": [
                            _sent(
                                1,
                                "\u201cHello,\u201d",
                                kind="dialogue",
                                speaker="unknown",
                                confidence="low",
                                quote={"chapter": 1, "block": 5, "quote": 1},
                                split_pair=1,
                            ),
                            _sent(2, " said Alice.", split_pair=1),
                        ],
                    }
                ],
            }
        ]
    }


def _write_script(tmp_path: Path) -> Path:
    import json

    path = tmp_path / "script.json"
    path.write_text(json.dumps(_tiny_script()), encoding="utf-8")
    return path


def test_mv4_real_beats_empty_text_on_tagged_quote(tmp_path: Path) -> None:
    from dev.eval_speakers import predictions_from_script

    script = _write_script(tmp_path)
    entries = [
        GoldEntry(
            chapter=1,
            block=5,
            quote=1,
            excerpt="\u201cHello,\u201d",
            speaker="Alice",
            book="b",
        )
    ]
    real = predictions_from_script(script, book="b")
    assert real[("b", 1, 5, 1)][0] == "Alice"  # explicit tag wins on real texts
    assert real[("b", 1, 5, 1)][2] == "explicit"

    def _by_real_key(context: QuoteContext) -> tuple[str, str, str]:
        return real[(context.book, context.chapter, context.block, context.quote)]

    scored_real = evaluate(entries, _by_real_key)
    assert scored_real.correct == 1
    from text.attribution import attribute_quotes

    by_empty = {
        (att.book, att.chapter, att.block, att.quote): (
            att.speaker,
            att.confidence,
            att.rule,
        )
        for att in attribute_quotes([QuoteContext.from_gold(e) for e in entries])
    }

    def _by_empty_key(context: QuoteContext) -> tuple[str, str, str]:
        return by_empty[(context.book, context.chapter, context.block, context.quote)]

    scored_empty = evaluate(entries, _by_empty_key)
    assert scored_empty.correct == 0  # empty texts cannot see the tag
    assert by_empty[("b", 1, 5, 1)][0] == "unknown"


def test_mv4_real_falls_back_for_gold_lines_missing_from_script(tmp_path: Path) -> None:
    from dev.eval_speakers import predictions_from_script

    real = predictions_from_script(_write_script(tmp_path), book="b")
    assert ("b", 1, 999, 1) not in real


def test_mv4_real_cli_smoke_and_requires_script(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    import yaml

    import dev.eval_speakers as eval_mod

    gold_dir = tmp_path / "gold"
    gold_dir.mkdir()
    (gold_dir / "g.yaml").write_text(
        yaml.safe_dump(
            [
                {
                    "book": "b",
                    "chapter": 1,
                    "block": 5,
                    "quote": 1,
                    "excerpt": "Hello",
                    "speaker": "Alice",
                }
            ]
        ),
        encoding="utf-8",
    )
    script = _write_script(tmp_path)
    assert (
        eval_mod.main(
            [
                "--predictor",
                "mv4-real",
                "--script",
                str(script),
                "--book",
                "b",
                "--gold-dir",
                str(gold_dir),
            ]
        )
        == 0
    )
    out = capsys.readouterr().out
    assert "real contexts: 1 script quote(s)" in out
    assert "1/1 gold line(s) matched" in out
    with pytest.raises(SystemExit):
        eval_mod.main(["--predictor", "mv4-real", "--gold-dir", str(gold_dir)])


# ---------------------------------------------------------------------------
# CA2: resolved predictor, --json-out, per-book and miss records
# ---------------------------------------------------------------------------


def test_evaluate_records_by_book_and_misses() -> None:
    entries = [
        GoldEntry(chapter=1, block=1, quote=1, excerpt="a line", speaker="Ana", book="a"),
        GoldEntry(chapter=1, block=1, quote=2, excerpt="b line", speaker="Marcus", book="b"),
        GoldEntry(
            chapter=1, block=2, quote=1, excerpt="c line", speaker="???", book="b", uncertain=True
        ),
    ]

    def _predict(context: QuoteContext) -> tuple[str, str, str]:
        if context.book == "a":
            return ("Ana", "high", "explicit")
        return ("Ana", "low", "fallback")

    result = evaluate(entries, _predict)
    assert result.by_book == {"a": (1, 1), "b": (0, 1)}
    assert result.misses == [
        {
            "key": ["b", 1, 1, 2],
            "excerpt": "b line",
            "gold": "Marcus",
            "predicted": "Ana",
            "rule": "fallback",
            "confidence": "low",
        }
    ]


def test_result_to_json_shape_and_round_trip() -> None:
    import json

    from dev.eval_speakers import result_to_json

    entries = [
        GoldEntry(chapter=1, block=1, quote=1, excerpt="a", speaker="Ana", book="a"),
        GoldEntry(chapter=1, block=1, quote=2, excerpt="b", speaker="Marcus", book="a"),
    ]

    def _predict(context: QuoteContext) -> tuple:
        if context.quote == 1:
            return ("Ana", "high", "explicit")
        return ("Ana", "low")

    payload = result_to_json(evaluate(entries, _predict), predictor_name="fake")
    assert payload == {
        "predictor": "fake",
        "overall": {"correct": 1, "total": 2},
        "by_book": {"a": {"correct": 1, "total": 2}},
        "by_rule": {"explicit": {"correct": 1, "total": 1}},
        "by_confidence": {
            "high": {"correct": 1, "total": 1},
            "low": {"correct": 0, "total": 1},
        },
        "misses": [
            {
                "key": ["a", 1, 1, 2],
                "excerpt": "b",
                "gold": "Marcus",
                "predicted": "Ana",
                "rule": None,
                "confidence": "low",
            }
        ],
    }
    assert json.loads(json.dumps(payload)) == payload


def test_main_json_out_writes_scores(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    import json

    import dev.eval_speakers as eval_mod

    gold_dir = tmp_path / "gold"
    gold_dir.mkdir()
    (gold_dir / "g.yaml").write_text(
        yaml.safe_dump(
            [_gold_dict(book="b", quote=1), _gold_dict(book="b", quote=2, speaker="Alice")]
        ),
        encoding="utf-8",
    )
    out = tmp_path / "nested" / "scores.json"
    assert eval_mod.main(["--gold-dir", str(gold_dir), "--json-out", str(out)]) == 0
    payload = json.loads(out.read_text(encoding="utf-8"))
    assert payload["overall"] == {"correct": 0, "total": 2}
    assert payload["by_book"] == {"b": {"correct": 0, "total": 2}}
    assert payload["by_confidence"] == {"low": {"correct": 0, "total": 2}}
    assert [m["key"] for m in payload["misses"]] == [["b", 1, 8, 1], ["b", 1, 8, 2]]
    assert "overall (certain lines): 0/2" in capsys.readouterr().out


def _resolved_cast(tmp_path: Path) -> Path:
    from text.cast import ALIASES_KEY, CHARACTERS_KEY, default_multivoice_cast, write_cast

    cast = default_multivoice_cast()
    cast[CHARACTERS_KEY] = {"alice_liddell": {"voice": "af_bella", "speed": 1.0}}
    cast[ALIASES_KEY] = {"alice_liddell": ["Alice"]}
    return write_cast(tmp_path / "cast.yaml", cast)


def _resolved_gold(tmp_path: Path) -> Path:
    gold_dir = tmp_path / "gold"
    gold_dir.mkdir()
    (gold_dir / "g.yaml").write_text(
        yaml.safe_dump(
            [
                {
                    "book": "b",
                    "chapter": 1,
                    "block": 5,
                    "quote": 1,
                    "excerpt": "Hello",
                    "speaker": "alice_liddell",
                }
            ]
        ),
        encoding="utf-8",
    )
    return gold_dir


def test_resolved_maps_surface_to_canonical_name(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    import dev.eval_speakers as eval_mod

    script = _write_script(tmp_path)
    cast = _resolved_cast(tmp_path)
    gold_dir = _resolved_gold(tmp_path)
    common = ["--gold-dir", str(gold_dir), "--script", str(script), "--book", "b"]
    # The rules say "Alice"; the canonical gold name is alice_liddell.
    assert eval_mod.main(["--predictor", "mv4-real", *common]) == 0
    assert "overall (certain lines): 0/1 = 0.0%" in capsys.readouterr().out
    out_json = tmp_path / "resolved.json"
    assert (
        eval_mod.main(
            ["--predictor", "resolved", "--cast", str(cast), "--json-out", str(out_json), *common]
        )
        == 0
    )
    out = capsys.readouterr().out
    assert "resolved rules from script.json (strict)" in out
    assert "overall (certain lines): 1/1 = 100.0%" in out
    import json

    assert json.loads(out_json.read_text(encoding="utf-8"))["overall"] == {
        "correct": 1,
        "total": 1,
    }


def test_resolved_needs_script_cast_and_strict_scoring(tmp_path: Path) -> None:
    import dev.eval_speakers as eval_mod

    script = _write_script(tmp_path)
    cast = _resolved_cast(tmp_path)
    gold_dir = _resolved_gold(tmp_path)
    with pytest.raises(SystemExit):  # --cast missing
        eval_mod.main(
            ["--predictor", "resolved", "--script", str(script), "--gold-dir", str(gold_dir)]
        )
    with pytest.raises(SystemExit):  # --script missing
        eval_mod.main(["--predictor", "resolved", "--cast", str(cast), "--gold-dir", str(gold_dir)])
    with pytest.raises(SystemExit):  # resolved scores strict only
        eval_mod.main(
            [
                "--predictor",
                "resolved",
                "--script",
                str(script),
                "--cast",
                str(cast),
                "--alias-aware",
                "--gold-dir",
                str(gold_dir),
            ]
        )
    missing = tmp_path / "missing.yaml"
    assert (
        eval_mod.main(
            [
                "--predictor",
                "resolved",
                "--script",
                str(script),
                "--cast",
                str(missing),
                "--gold-dir",
                str(gold_dir),
            ]
        )
        == 1
    )


# ---------------------------------------------------------------------------
# CA2 review fixes: repeatable --book/--script/--cast, no-anchor misses
# ---------------------------------------------------------------------------


def _book_script(tmp_path: Path, name: str, surname: str) -> Path:
    """Tiny script (one tagged quote) whose quote is attributed to ``surname``."""
    import json

    folder = tmp_path / name
    folder.mkdir()
    path = folder / "script.json"
    path.write_text(json.dumps(_tiny_script()).replace("Alice", surname), encoding="utf-8")
    return path


def _book_cast(tmp_path: Path, name: str, surname: str, canonical: str) -> Path:
    from text.cast import ALIASES_KEY, CHARACTERS_KEY, default_multivoice_cast, write_cast

    cast = default_multivoice_cast()
    cast[CHARACTERS_KEY] = {canonical: {"voice": "af_bella", "speed": 1.0}}
    cast[ALIASES_KEY] = {canonical: [surname]}
    return write_cast(tmp_path / f"{name}-cast.yaml", cast)


def _two_book_gold(tmp_path: Path, rows: list[dict[str, object]]) -> Path:
    gold_dir = tmp_path / "gold"
    gold_dir.mkdir()
    (gold_dir / "g.yaml").write_text(yaml.safe_dump(rows), encoding="utf-8")
    return gold_dir


def test_repeated_book_script_cast_pair_by_position(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    import dev.eval_speakers as eval_mod

    script_a = _book_script(tmp_path, "a", "Alice")
    script_b = _book_script(tmp_path, "b", "Bob")
    cast_a = _book_cast(tmp_path, "a", "Alice", "alice_liddell")
    cast_b = _book_cast(tmp_path, "b", "Bob", "bob_smith")
    gold_dir = _two_book_gold(
        tmp_path,
        [
            {
                "book": "a",
                "chapter": 1,
                "block": 5,
                "quote": 1,
                "excerpt": "Hi",
                "speaker": "alice_liddell",
            },
            {
                "book": "b",
                "chapter": 1,
                "block": 5,
                "quote": 1,
                "excerpt": "Hi",
                "speaker": "bob_smith",
            },
        ],
    )
    assert (
        eval_mod.main(
            [
                "--predictor",
                "resolved",
                "--gold-dir",
                str(gold_dir),
                "--book",
                "a",
                "--script",
                str(script_a),
                "--cast",
                str(cast_a),
                "--book",
                "b",
                "--script",
                str(script_b),
                "--cast",
                str(cast_b),
            ]
        )
        == 0
    )
    out = capsys.readouterr().out
    assert "overall (certain lines): 2/2 = 100.0%" in out
    assert "2/2 gold line(s) matched" in out


def test_book_script_cast_counts_must_match(tmp_path: Path) -> None:
    import dev.eval_speakers as eval_mod

    script_a = _book_script(tmp_path, "a", "Alice")
    cast_a = _book_cast(tmp_path, "a", "Alice", "alice_liddell")
    gold_dir = _two_book_gold(
        tmp_path,
        [{"book": "a", "chapter": 1, "block": 5, "quote": 1, "excerpt": "Hi", "speaker": "x"}],
    )
    with pytest.raises(SystemExit):  # two --book, one --script
        eval_mod.main(
            [
                "--predictor",
                "mv4-real",
                "--gold-dir",
                str(gold_dir),
                "--book",
                "a",
                "--book",
                "b",
                "--script",
                str(script_a),
            ]
        )
    with pytest.raises(SystemExit):  # one --book, two --cast
        eval_mod.main(
            [
                "--predictor",
                "resolved",
                "--gold-dir",
                str(gold_dir),
                "--book",
                "a",
                "--script",
                str(script_a),
                "--cast",
                str(cast_a),
                "--cast",
                str(cast_a),
            ]
        )


def test_gold_from_unlisted_book_is_excluded_and_counted(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    import dev.eval_speakers as eval_mod

    script_a = _book_script(tmp_path, "a", "Alice")
    cast_a = _book_cast(tmp_path, "a", "Alice", "alice_liddell")
    gold_dir = _two_book_gold(
        tmp_path,
        [
            {
                "book": "a",
                "chapter": 1,
                "block": 5,
                "quote": 1,
                "excerpt": "Hi",
                "speaker": "alice_liddell",
            },
            {
                "book": "c",
                "chapter": 1,
                "block": 5,
                "quote": 1,
                "excerpt": "Hi",
                "speaker": "carol",
            },
        ],
    )
    assert (
        eval_mod.main(
            [
                "--predictor",
                "resolved",
                "--gold-dir",
                str(gold_dir),
                "--book",
                "a",
                "--script",
                str(script_a),
                "--cast",
                str(cast_a),
            ]
        )
        == 0
    )
    out = capsys.readouterr().out
    assert "overall (certain lines): 1/1 = 100.0%" in out
    assert "excluded 1 gold line(s)" in out
    assert "'c'" in out


def test_gold_line_without_script_quote_is_no_anchor(tmp_path: Path) -> None:
    import json

    import dev.eval_speakers as eval_mod

    script = _write_script(tmp_path)
    gold_dir = _two_book_gold(
        tmp_path,
        [
            {
                "book": "b",
                "chapter": 1,
                "block": 5,
                "quote": 1,
                "excerpt": "Hi",
                "speaker": "Alice",
            },
            {
                "book": "b",
                "chapter": 1,
                "block": 5,
                "quote": 9,
                "excerpt": "Gone",
                "speaker": "Alice",
            },
        ],
    )
    out_json = tmp_path / "scores.json"
    assert (
        eval_mod.main(
            [
                "--predictor",
                "mv4-real",
                "--gold-dir",
                str(gold_dir),
                "--book",
                "b",
                "--script",
                str(script),
                "--json-out",
                str(out_json),
            ]
        )
        == 0
    )
    payload = json.loads(out_json.read_text(encoding="utf-8"))
    assert payload["misses"] == [
        {
            "key": ["b", 1, 5, 9],
            "excerpt": "Gone",
            "gold": "Alice",
            "predicted": "unknown",
            "rule": "no-anchor",
            "confidence": "low",
        }
    ]
    assert payload["by_rule"]["no-anchor"] == {"correct": 0, "total": 1}


def _rows_gold(gold_dir: Path, rows: list[dict[str, object]]) -> Path:
    gold_dir.mkdir(exist_ok=True)
    (gold_dir / "g.yaml").write_text(yaml.safe_dump(rows), encoding="utf-8")
    return gold_dir


def _ana_row(speaker: str = "Ana", quote: int = 1, book: str = "b") -> dict[str, object]:
    return {
        "book": book,
        "chapter": 1,
        "block": 1,
        "quote": quote,
        "excerpt": "a",
        "speaker": speaker,
    }


def test_gold_fingerprint_pins_serialized_form() -> None:
    import hashlib

    entry = GoldEntry(chapter=1, block=1, quote=1, excerpt="a", speaker="Ana", book="b")
    expected = hashlib.sha256(b'[["b", 1, 1, 1, "Ana", false]]').hexdigest()
    assert gold_fingerprint([entry]) == expected


def test_gold_fingerprint_ignores_order() -> None:
    ana = GoldEntry(chapter=1, block=1, quote=1, excerpt="a", speaker="Ana", book="b")
    marcus = GoldEntry(
        chapter=1, block=1, quote=2, excerpt="b", speaker="Marcus", book="b", uncertain=True
    )
    first = gold_fingerprint([ana, marcus])
    assert len(first) == 64
    assert gold_fingerprint([marcus, ana]) == first


def test_gold_fingerprint_changes_when_one_speaker_or_flag_changes() -> None:
    ana = GoldEntry(chapter=1, block=1, quote=1, excerpt="a", speaker="Ana", book="b")
    marcus = GoldEntry(chapter=1, block=1, quote=2, excerpt="b", speaker="Marcus", book="b")
    relabelled = GoldEntry(chapter=1, block=1, quote=2, excerpt="b", speaker="Ana", book="b")
    unsure = GoldEntry(
        chapter=1, block=1, quote=2, excerpt="b", speaker="Marcus", book="b", uncertain=True
    )
    base = gold_fingerprint([ana, marcus])
    assert gold_fingerprint([ana, relabelled]) != base
    assert gold_fingerprint([ana, unsure]) != base


def test_main_json_gold_fingerprint_stable_then_changes(tmp_path: Path) -> None:
    import json

    import dev.eval_speakers as eval_mod

    gold_dir = _rows_gold(tmp_path / "gold", [_ana_row(), _ana_row("Marcus", 2)])

    def _run(name: str) -> str:
        out = tmp_path / name
        assert eval_mod.main(["--gold-dir", str(gold_dir), "--json-out", str(out)]) == 0
        return json.loads(out.read_text(encoding="utf-8"))["gold_fingerprint"]

    first = _run("one.json")
    assert _run("two.json") == first
    _rows_gold(gold_dir, [_ana_row(), _ana_row("Ana", 2)])  # same count, one speaker relabelled
    assert _run("three.json") != first


def test_gold_fingerprint_covers_only_scored_books(tmp_path: Path) -> None:
    import json

    import dev.eval_speakers as eval_mod

    script_a = _book_script(tmp_path, "a", "Alice")
    cast_a = _book_cast(tmp_path, "a", "Alice", "alice_liddell")
    rows_a = {"book": "a", "chapter": 1, "block": 5, "quote": 1, "excerpt": "Hi"}
    gold_dir = _rows_gold(
        tmp_path / "gold",
        [{**rows_a, "speaker": "alice_liddell"}, {**rows_a, "book": "c", "speaker": "carol"}],
    )

    def _run(name: str) -> str:
        out = tmp_path / name
        argv = [
            "--predictor",
            "resolved",
            "--gold-dir",
            str(gold_dir),
            "--book",
            "a",
            "--script",
            str(script_a),
            "--cast",
            str(cast_a),
            "--json-out",
            str(out),
        ]
        assert eval_mod.main(argv) == 0
        return json.loads(out.read_text(encoding="utf-8"))["gold_fingerprint"]

    first = _run("one.json")
    scored = GoldEntry(chapter=1, block=5, quote=1, excerpt="Hi", speaker="alice_liddell", book="a")
    assert first == gold_fingerprint([scored])
    _rows_gold(
        gold_dir,
        [{**rows_a, "speaker": "alice_liddell"}, {**rows_a, "book": "c", "speaker": "dave"}],
    )
    assert _run("two.json") == first  # an unscored book's line does not move it


# ---------------------------------------------------------------------------
# CA7: --names canonicalizes both sides before strict matching.


def test_evaluate_names_canonicalize_gold_and_prediction() -> None:
    from dev.eval_speakers import GoldEntry as Entry

    lookup = {"lizzy": "Elizabeth Bennet", "elizabeth bennet": "Elizabeth Bennet"}
    entries = [
        Entry(chapter=1, block=1, quote=1, excerpt="a", speaker="Lizzy", book="b"),
        Entry(chapter=1, block=1, quote=2, excerpt="b", speaker="Mary Bennet", book="b"),
    ]

    def _always_elizabeth(context: QuoteContext) -> tuple[str, str]:
        return ("Elizabeth Bennet", "high")

    plain = evaluate(entries, _always_elizabeth)
    named = evaluate(entries, _always_elizabeth, names={"b": lookup})
    assert (plain.correct, plain.certain) == (0, 2)
    assert (named.correct, named.certain) == (1, 2)
    assert [m["gold"] for m in named.misses] == ["Mary Bennet"]


def _names_file(tmp_path: Path) -> Path:
    path = tmp_path / "names.yaml"
    path.write_text(
        yaml.safe_dump({"book": "b", "names": {"Alice Liddell": ["alice_liddell"]}}),
        encoding="utf-8",
    )
    return path


def test_names_pair_with_book_and_canonicalize_resolved_run(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    import dev.eval_speakers as eval_mod

    script = _write_script(tmp_path)
    cast = _resolved_cast(tmp_path)
    gold_dir = tmp_path / "gold"
    gold_dir.mkdir()
    (gold_dir / "g.yaml").write_text(
        yaml.safe_dump(
            [
                {
                    "book": "b",
                    "chapter": 1,
                    "block": 5,
                    "quote": 1,
                    "excerpt": "Hello",
                    "speaker": "Alice Liddell",
                }
            ]
        ),
        encoding="utf-8",
    )
    common = [
        "--gold-dir", str(gold_dir), "--script", str(script), "--book", "b",
        "--cast", str(cast), "--predictor", "resolved",
    ]  # fmt: skip
    assert eval_mod.main(common) == 0
    assert "overall (certain lines): 0/1 = 0.0%" in capsys.readouterr().out
    assert eval_mod.main([*common, "--names", str(_names_file(tmp_path))]) == 0
    assert "overall (certain lines): 1/1 = 100.0%" in capsys.readouterr().out


def test_names_need_a_book_each(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    import dev.eval_speakers as eval_mod

    gold_dir = tmp_path / "gold"
    gold_dir.mkdir()
    (gold_dir / "g.yaml").write_text(
        yaml.safe_dump(
            [{"book": "b", "chapter": 1, "block": 5, "quote": 1, "excerpt": "x", "speaker": "A"}]
        ),
        encoding="utf-8",
    )
    with pytest.raises(SystemExit):
        eval_mod.main(["--gold-dir", str(gold_dir), "--names", str(_names_file(tmp_path))])
    assert "paired by position" in capsys.readouterr().err


def test_names_that_change_no_speaker_keep_the_gold_fingerprint(tmp_path: Path) -> None:
    import json

    import dev.eval_speakers as eval_mod

    script = _write_script(tmp_path)
    cast = _resolved_cast(tmp_path)
    gold_dir = _resolved_gold(tmp_path)
    common = [
        "--gold-dir", str(gold_dir), "--script", str(script), "--book", "b",
        "--cast", str(cast), "--predictor", "resolved",
    ]  # fmt: skip
    plain, unchanged, changed = tmp_path / "p.json", tmp_path / "u.json", tmp_path / "c.json"
    identity = tmp_path / "identity.yaml"
    identity.write_text(
        yaml.safe_dump({"book": "b", "names": {"alice_liddell": []}}), encoding="utf-8"
    )
    renaming = tmp_path / "renaming.yaml"
    renaming.write_text(
        yaml.safe_dump({"book": "b", "names": {"Alice Liddell": ["alice_liddell"]}}),
        encoding="utf-8",
    )
    assert eval_mod.main([*common, "--json-out", str(plain)]) == 0
    assert eval_mod.main([*common, "--names", str(identity), "--json-out", str(unchanged)]) == 0
    assert eval_mod.main([*common, "--names", str(renaming), "--json-out", str(changed)]) == 0
    fp = lambda p: json.loads(p.read_text(encoding="utf-8"))["gold_fingerprint"]  # noqa: E731
    assert fp(unchanged) == fp(plain)
    assert fp(changed) != fp(plain)
