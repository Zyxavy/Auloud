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
"""CA3: re-anchor speaker gold onto a new draft script (dev-only, tests).

Synthetic script and gold only; the real run is dev/reanchor_gold.py on the
Standard Ebooks draft. Seams: normalize (text folding), main (the CLI the
orchestrator runs: writes the new gold file and the report, or exits 1),
and check_speakers (the speaker assert main enforces).
"""

from __future__ import annotations

import json
from pathlib import Path

import yaml

from dev.reanchor_gold import check_speakers, main, normalize

HEADER = "# Synthetic gold header: keep me"
MACHINE = "# machine: unknown (fallback, low)"
LQ, RQ, EM = chr(0x201C), chr(0x201D), chr(0x2014)


def _dlg(text: str, chapter: int, block: int, quote: int) -> dict:
    return {
        "kind": "dialogue",
        "text": text,
        "quote": {"chapter": chapter, "block": block, "quote": quote},
    }


def _narr(text: str) -> dict:
    return {"kind": "narration", "text": text}


def _write_script(path: Path, chapters: list) -> Path:
    """chapters: [(chapter_no, [(block_id, [sentence, ...]), ...]), ...]"""
    data = {
        "chapters": [
            {
                "chapter": number,
                "title": f"Chapter {number}",
                "blocks": [{"id": bid, "sentences": sents} for bid, sents in blocks],
            }
            for number, blocks in chapters
        ]
    }
    path.write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
    return path


def _entry(chapter: int, block: int, quote: int, excerpt: str, speaker: str, **extra) -> dict:
    return {
        "book": "crime-and-punishment",
        "chapter": chapter,
        "block": block,
        "quote": quote,
        "excerpt": excerpt,
        "speaker": speaker,
        **extra,
    }


def _write_gold(path: Path, entries: list) -> Path:
    parts = [HEADER]
    for entry in entries:
        parts.append(MACHINE)
        parts.append(
            yaml.safe_dump([entry], sort_keys=True, allow_unicode=True, width=10**9).rstrip("\n")
        )
    path.write_text("\n".join(parts) + "\n", encoding="utf-8")
    return path


def _argv(tmp_path: Path, gold_entries: list, chapters: list, resolutions: list | None):
    gold = _write_gold(tmp_path / "old.yaml", gold_entries)
    script = _write_script(tmp_path / "script.json", chapters)
    out = tmp_path / "new.yaml"
    report = tmp_path / "report.txt"
    argv = [
        "--gold",
        str(gold),
        "--script",
        str(script),
        "--out",
        str(out),
        "--report",
        str(report),
    ]
    if resolutions is not None:
        res = tmp_path / "resolutions.yaml"
        res.write_text(yaml.safe_dump(resolutions, allow_unicode=True), encoding="utf-8")
        argv += ["--resolutions", str(res)]
    return argv, out, report


def _run(tmp_path: Path, gold_entries: list, chapters: list, resolutions: list | None = None):
    argv, out, report = _argv(tmp_path, gold_entries, chapters, resolutions)
    code = main(argv)
    entries = yaml.safe_load(out.read_text(encoding="utf-8")) or [] if out.exists() else []
    return code, entries, report.read_text(encoding="utf-8") if report.exists() else ""


def test_normalize_folds_quotes_dashes_and_ellipsis() -> None:
    assert normalize(LQ + "Hm" + chr(0x2026) + " yes, go") == '"Hm...yes, go'
    assert normalize("Hm" + chr(0xFEFF) + " " + chr(0x2026) + " yes") == normalize("Hm... yes")
    assert normalize("I - now") == normalize("I" + EM + "now")
    assert normalize("wait" + EM + "what") == "waitwhat"
    assert normalize("pot-house") == normalize("pothouse")
    assert normalize("wait" + chr(0x2013) + "what") == "waitwhat"
    assert normalize("I  knew\n it") == "I knew it"
    assert normalize("it" + chr(0x2019) + "s") == "it's"
    assert normalize("Hm...") == normalize("Hm" + chr(0x2026)) == normalize("Hm")


def test_unique_match_moves_anchor_across_chapter_shift(tmp_path: Path, capsys) -> None:
    gold = [
        _entry(
            1,
            8,
            1,
            "I want to attempt a thing like that",
            "default_female",
            surface="she",
            uncertain=True,
        )
    ]
    chapters = [
        (1, [(2, [_narr("Front matter.")])]),
        (
            3,
            [
                (
                    12,
                    [
                        _narr("She said:"),
                        _dlg(
                            LQ + "I want to attempt a thing like that, and am frightened." + RQ,
                            3,
                            12,
                            2,
                        ),
                    ],
                )
            ],
        ),
    ]
    code, entries, report = _run(tmp_path, gold, chapters)
    assert code == 0
    assert entries == [
        _entry(
            3,
            12,
            2,
            "I want to attempt a thing like that",
            "default_female",
            surface="she",
            uncertain=True,
        )
    ]
    assert "kept: 1, no match: 0, multiple: 0" in capsys.readouterr().out


def test_no_match_goes_to_report_with_closest_quotes(tmp_path: Path) -> None:
    gold = [_entry(1, 8, 1, "Gone entirely from this script", "Raskolnikov")]
    chapters = [(2, [(4, [_dlg(LQ + "Hey there, German hatter." + RQ, 2, 4, 1)])])]
    code, entries, report = _run(tmp_path, gold, chapters)
    assert code == 0
    assert entries == []
    assert "NO MATCH" in report
    assert "Gone entirely from this script" in report
    assert "chapter 2 block 4 quote 1" in report


def test_two_matches_are_reported_with_both_candidates(tmp_path: Path) -> None:
    gold = [_entry(1, 11, 1, "I knew it,", "default_male")]
    chapters = [
        (2, [(5, [_dlg(LQ + "I knew it," + RQ, 2, 5, 1)])]),
        (3, [(9, [_dlg(LQ + "Yes." + RQ, 3, 9, 3), _dlg(LQ + "I knew it," + RQ, 3, 9, 4)])]),
    ]
    code, entries, report = _run(tmp_path, gold, chapters)
    assert code == 0
    assert entries == []
    assert "MULTIPLE" in report
    assert "chapter 2 block 5 quote 1" in report
    assert "chapter 3 block 9 quote 4" in report
    assert "kept: 0, no match: 0, multiple: 1" in report


def test_curly_quotes_dash_and_ellipsis_still_match(tmp_path: Path) -> None:
    gold = [_entry(1, 8, 1, '"Hm... yes, I\'m going - now"', "Raskolnikov")]
    chapters = [
        (
            4,
            [
                (
                    6,
                    [
                        _dlg(
                            LQ
                            + "Hm"
                            + chr(0x2026)
                            + " yes, I"
                            + chr(0x2019)
                            + "m going"
                            + EM
                            + "now."
                            + RQ,
                            4,
                            6,
                            2,
                        )
                    ],
                )
            ],
        )
    ]
    code, entries, _ = _run(tmp_path, gold, chapters)
    assert code == 0
    assert entries == [_entry(4, 6, 2, '"Hm... yes, I\'m going - now"', "Raskolnikov")]


def test_speaker_and_other_fields_are_never_changed(tmp_path: Path) -> None:
    gold = [
        _entry(1, 8, 1, "Hey there, German hatter", "Sonya Marmeladova", surface="the young woman"),
        _entry(1, 10, 1, "I knew it,", "default_male", uncertain=True),
    ]
    chapters = [
        (
            2,
            [
                (9, [_dlg(LQ + "Hey there, German hatter." + RQ, 2, 9, 1)]),
                (10, [_dlg(LQ + "I knew it," + RQ, 2, 10, 1)]),
            ],
        ),
    ]
    code, entries, _ = _run(tmp_path, gold, chapters)
    assert code == 0
    assert [(e["speaker"], e.get("surface"), e.get("uncertain"), e["book"]) for e in entries] == [
        ("Sonya Marmeladova", "the young woman", None, "crime-and-punishment"),
        ("default_male", None, True, "crime-and-punishment"),
    ]


def test_header_and_machine_comments_are_kept(tmp_path: Path) -> None:
    gold = [_entry(1, 8, 1, "Hey there, German hatter", "Raskolnikov")]
    chapters = [(2, [(9, [_dlg(LQ + "Hey there, German hatter." + RQ, 2, 9, 1)])])]
    argv, out, _ = _argv(tmp_path, gold, chapters, None)
    assert main(argv) == 0
    text = out.read_text(encoding="utf-8")
    assert text.startswith(HEADER + "\n")
    assert MACHINE + "\n- block: 9\n" in text


def test_check_speakers_flags_a_changed_speaker() -> None:
    old = [_entry(1, 8, 1, "I knew it,", "default_male")]
    same = [_entry(2, 5, 1, "I knew it,", "default_male")]
    changed = [_entry(2, 5, 1, "I knew it,", "Porfiry Petrovich")]
    assert check_speakers(old, same) == []
    assert check_speakers(old, changed) != []


def test_halves_of_one_quote_collide_and_are_reported(tmp_path: Path) -> None:
    gold = [
        _entry(1, 52, 1, "I want to attempt a thing like that", "default_female"),
        _entry(1, 53, 1, "and am frightened", "default_female"),
        _entry(1, 60, 1, "Hey there, German hatter", "Raskolnikov"),
    ]
    chapters = [
        (
            2,
            [
                (
                    52,
                    [
                        _dlg(
                            LQ + "I want to attempt a thing like that, and am frightened." + RQ,
                            2,
                            52,
                            1,
                        )
                    ],
                ),
                (60, [_dlg(LQ + "Hey there, German hatter." + RQ, 2, 60, 1)]),
            ],
        ),
    ]
    code, entries, report = _run(tmp_path, gold, chapters)
    assert code == 0
    assert entries == [_entry(2, 60, 1, "Hey there, German hatter", "Raskolnikov")]
    assert "COLLISION" in report
    assert "I want to attempt a thing like that" in report
    assert "and am frightened" in report
    assert "collision: 2" in report


def test_partial_excerpt_is_flagged_for_review(tmp_path: Path) -> None:
    gold = [_entry(1, 4, 1, "German hatter", "Raskolnikov")]
    chapters = [(2, [(4, [_dlg(LQ + "Hey there, German hatter." + RQ, 2, 4, 1)])])]
    code, entries, report = _run(tmp_path, gold, chapters)
    assert code == 0
    assert entries == [_entry(2, 4, 1, "German hatter", "Raskolnikov")]
    assert "REVIEW" in report
    assert "German hatter" in report.split("REVIEW", 1)[1]


def test_full_quote_match_is_not_flagged_for_review(tmp_path: Path) -> None:
    quote = LQ + "Hey there, German hatter." + RQ
    gold = [_entry(1, 4, 1, quote, "Raskolnikov")]
    chapters = [(2, [(4, [_dlg(quote, 2, 4, 1)])])]
    code, entries, report = _run(tmp_path, gold, chapters)
    assert code == 0
    assert entries == [_entry(2, 4, 1, quote, "Raskolnikov")]
    assert "REVIEW" not in report


def test_resolution_anchor_moves_entry_and_keeps_speaker(tmp_path: Path) -> None:
    gold = [_entry(1, 8, 1, "Gone entirely from this script", "Raskolnikov")]
    chapters = [(2, [(4, [_dlg(LQ + "Hey there, German hatter." + RQ, 2, 4, 1)])])]
    res = [
        {
            "old_chapter": 1,
            "old_block": 8,
            "old_quote": 1,
            "action": "anchor",
            "chapter": 2,
            "block": 4,
            "quote": 1,
            "reason": "same speech, reworded in this edition",
        }
    ]
    code, entries, report = _run(tmp_path, gold, chapters, res)
    assert code == 0
    assert entries == [_entry(2, 4, 1, "Gone entirely from this script", "Raskolnikov")]
    assert "NO MATCH" not in report


def test_resolution_drop_leaves_entry_out_with_reason(tmp_path: Path) -> None:
    gold = [_entry(1, 11, 1, "I knew it,", "default_male")]
    chapters = [
        (2, [(5, [_dlg(LQ + "I knew it," + RQ, 2, 5, 1)])]),
        (3, [(9, [_dlg(LQ + "I knew it," + RQ, 3, 9, 4)])]),
    ]
    res = [
        {
            "excerpt_prefix": "I knew it",
            "action": "drop",
            "reason": "generic line, speaker not settled by text",
        }
    ]
    code, entries, report = _run(tmp_path, gold, chapters, res)
    assert code == 0
    assert entries == []
    assert "MULTIPLE" not in report
    assert "DROPPED" in report
    assert "generic line, speaker not settled by text" in report
    assert "dropped: 1" in report


def test_resolution_anchor_onto_taken_quote_collides(tmp_path: Path) -> None:
    gold = [
        _entry(1, 8, 1, "Hey there, German hatter", "Raskolnikov"),
        _entry(1, 9, 1, "Gone entirely from this script", "Porfiry Petrovich"),
    ]
    chapters = [(2, [(4, [_dlg(LQ + "Hey there, German hatter." + RQ, 2, 4, 1)])])]
    res = [
        {
            "old_chapter": 1,
            "old_block": 9,
            "old_quote": 1,
            "action": "anchor",
            "chapter": 2,
            "block": 4,
            "quote": 1,
            "reason": "test: point at the quote already taken",
        }
    ]
    code, entries, report = _run(tmp_path, gold, chapters, res)
    assert code == 0
    assert entries == []
    assert "COLLISION" in report
    assert "collision: 2" in report


def test_resolution_anchor_to_missing_quote_fails(tmp_path: Path) -> None:
    gold = [_entry(1, 8, 1, "Hey there, German hatter", "Raskolnikov")]
    chapters = [(2, [(4, [_dlg(LQ + "Hey there, German hatter." + RQ, 2, 4, 1)])])]
    res = [
        {
            "excerpt_prefix": "Hey there",
            "action": "anchor",
            "chapter": 9,
            "block": 9,
            "quote": 9,
            "reason": "no such quote",
        }
    ]
    argv, out, _ = _argv(tmp_path, gold, chapters, res)
    assert main(argv) == 1
    assert not out.exists()


def test_resolution_matching_no_entry_fails(tmp_path: Path) -> None:
    gold = [_entry(1, 8, 1, "Hey there, German hatter", "Raskolnikov")]
    chapters = [(2, [(4, [_dlg(LQ + "Hey there, German hatter." + RQ, 2, 4, 1)])])]
    res = [{"excerpt_prefix": "No such line", "action": "drop", "reason": "typo"}]
    argv, _, _ = _argv(tmp_path, gold, chapters, res)
    assert main(argv) == 1
