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

"""CA7: compare blind labels with the rules, build the second look, write the gold.

Synthetic script and labels only (no book text). Checks: labels join to predictions by
id, variant names agree after canonicalization, the cast alias trap is a disagreement,
an unknown label id is an error, the second-look packet never says which label the
rules gave, the candidate letters vary, write refuses missing or extra second-look
answers, and the written gold loads with the eval loader.
"""

from __future__ import annotations

import json
import re
from pathlib import Path

import pytest
import yaml

from dev import compare_labels as cl
from dev.eval_speakers import load_gold_entries
from dev.speaker_names import NamesError

BOOK = "test-book"

# (block, speech, tag, reviewer label, reviewer uncertain). The tag says "Alice" everywhere
# except block 6, where the cast alias maps "Mr. Bennet" to the character "Mrs. Bennet".
QUOTES = [
    (5, "“Hello,”", " said Alice.", "Miss Liddell", False),
    (6, "“Tea?”", " said Mr. Bennet.", "Mr. Bennet", False),
    (7, "“Yes,”", " said Alice.", "Mad Hatter", True),
    (8, "“Done,”", " said Alice.", "Alice Liddell", False),
    (9, "“Why?”", " said Alice.", "Mrs. Bennet", False),
    (10, "“Oh,”", " said Alice.", "Lizzy", False),
    (11, "“Ah,”", " said Alice.", "Elizabeth Bennet", False),
    (12, "“Eh,”", " said Alice.", "Elizabeth Bennet", False),
    (13, "“Mm,”", " said Alice.", "default_female", False),
    (14, "“Hm,”", " said Alice.", "Elizabeth Bennet", False),
]
RULES = {6: "Mrs. Bennet"}  # every other block: the rules say Alice Liddell
DISAGREE = [6, 7, 9, 10, 11, 12, 13, 14]


def _sentence(sid: int, text: str, **extra: object) -> dict:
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


def _script(tmp_path: Path, *, second_chapter: bool = False) -> Path:
    blocks = []
    for n, (block, speech, tag, _label, _uncertain) in enumerate(QUOTES):
        blocks.append(
            {
                "id": block,
                "type": "para",
                "sentences": [
                    _sentence(
                        2 * n + 1,
                        speech,
                        kind="dialogue",
                        speaker="unknown",
                        confidence="low",
                        quote={"chapter": 1, "block": block, "quote": 1},
                        split_pair=1,
                    ),
                    _sentence(2 * n + 2, tag, split_pair=1),
                ],
            }
        )
    chapter = {"spec_version": "1.0", "chapter": 1, "title": "One", "duration_ms": 0}
    chapter["blocks"] = blocks
    chapters = [chapter]
    if second_chapter:
        two = {"spec_version": "1.0", "chapter": 2, "title": "Two", "duration_ms": 0}
        two["blocks"] = [
            {
                "id": 1,
                "type": "para",
                "sentences": [
                    _sentence(
                        901,
                        "“Ok,”",
                        kind="dialogue",
                        speaker="unknown",
                        confidence="low",
                        quote={"chapter": 2, "block": 1, "quote": 1},
                        split_pair=1,
                    ),
                    _sentence(902, " said Alice.", split_pair=1),
                ],  # fmt: skip
            }
        ]
        chapters.append(two)
    path = tmp_path / "script.json"
    path.write_text(json.dumps({"book_id": BOOK, "chapters": chapters}), encoding="utf-8")
    return path


def _cast(tmp_path: Path) -> Path:
    from text.cast import ALIASES_KEY, CHARACTERS_KEY, default_multivoice_cast, write_cast

    cast = default_multivoice_cast()
    cast[CHARACTERS_KEY] = {
        name: {"voice": "af_bella", "speed": 1.0} for name in ("Alice Liddell", "Mrs. Bennet")
    }
    cast[ALIASES_KEY] = {"Alice Liddell": ["Alice"], "Mrs. Bennet": ["Mr. Bennet"]}
    return write_cast(tmp_path / "cast.yaml", cast)


def _names(tmp_path: Path) -> Path:
    path = tmp_path / "names.yaml"
    names = {
        "Alice Liddell": ["Miss Liddell"],
        "Elizabeth Bennet": ["Lizzy"],
        "Mrs. Bennet": [],
    }
    path.write_text(yaml.safe_dump({"book": BOOK, "names": names}), encoding="utf-8")
    return path


def _labels(tmp_path: Path, extra: list[dict] | None = None) -> Path:
    labels = tmp_path / "labels"
    labels.mkdir(exist_ok=True)
    rows = [
        {"id": f"ch1-b{block}-q1", "speaker": label, "uncertain": unc, "reason": "test"}
        for block, _speech, _tag, label, unc in QUOTES
    ]
    rows += extra or []
    (labels / "labels-01.yaml").write_text(
        yaml.safe_dump(rows, allow_unicode=True, sort_keys=False), encoding="utf-8"
    )
    return labels


def _compare(
    tmp_path: Path,
    *,
    extra: list[dict] | None = None,
    seed: int = 7,
    min_quotes: int = 1,
    second_chapter: bool = False,
):
    out = tmp_path / "out"
    counts = cl.compare(
        _labels(tmp_path, extra),
        _script(tmp_path, second_chapter=second_chapter),
        _cast(tmp_path),
        _names(tmp_path),
        BOOK,
        out,
        seed=seed,
        min_quotes=min_quotes,
    )
    return counts, out


def _key(out: Path) -> list[dict]:
    return yaml.safe_load((out / cl.SECOND_LOOK_KEY).read_text(encoding="utf-8"))


def _block_of(qid: str) -> int:
    return int(qid.split("-b")[1].split("-")[0])


def _answers(out: Path, *, drop: str | None = None, extra: list[dict] | None = None) -> Path:
    rows = []
    for row in _key(out):
        if row["id"] == drop:
            continue
        block = _block_of(row["id"])
        if block == 12:
            speaker = "an unnamed man"
        else:
            speaker = "Lizzy" if block == 10 else ("A" if block == 7 else "B")
        rows.append({"id": row["id"], "speaker": speaker, "uncertain": block == 7, "reason": "t"})
    rows += extra or []
    path = out / "second-look-labels.yaml"
    path.write_text(yaml.safe_dump(rows, allow_unicode=True, sort_keys=False), encoding="utf-8")
    return path


def test_compare_counts_and_joins_by_id(tmp_path: Path) -> None:
    counts, out = _compare(tmp_path)
    assert counts == cl.CompareCounts(labels=10, agreements=2, disagreements=8, uncertain=1)
    agreed = yaml.safe_load((out / cl.AGREEMENTS).read_text(encoding="utf-8"))
    assert [r["block"] for r in agreed] == [5, 8]
    assert agreed[0]["speaker"] == "Alice Liddell"
    assert agreed[0]["excerpt"] == "“Hello,”"
    assert "uncertain" not in agreed[0]


def test_variant_name_agrees_after_canonicalization(tmp_path: Path) -> None:
    _counts, out = _compare(tmp_path)
    blocks = [r["block"] for r in yaml.safe_load((out / cl.AGREEMENTS).read_text(encoding="utf-8"))]
    assert 5 in blocks  # label "Miss Liddell", rules "Alice Liddell"
    assert all(_block_of(row["id"]) != 5 for row in _key(out))


def test_cast_alias_trap_is_a_disagreement(tmp_path: Path) -> None:
    _counts, out = _compare(tmp_path)
    row = next(r for r in _key(out) if r["id"] == "ch1-b6-q1")
    assert {row["A"], row["B"]} == {"Mr. Bennet", "Mrs. Bennet"}


def test_unknown_label_id_is_an_error(tmp_path: Path) -> None:
    bogus = [{"id": "ch1-b99-q1", "speaker": "A", "uncertain": False, "reason": "x"}]
    with pytest.raises(cl.CompareError, match="ch1-b99-q1 is not in the script"):
        _compare(tmp_path, extra=bogus)


def test_second_look_never_says_which_label_the_rules_gave(tmp_path: Path) -> None:
    _counts, out = _compare(tmp_path)
    text = (out / cl.SECOND_LOOK).read_text(encoding="utf-8")
    leak = re.search(
        r"\b(rule|predicted|prediction|confidence|explicit|pronoun|fallback|alternation|continuation)\b",
        text,
        re.IGNORECASE,
    )
    assert leak is None, leak
    assert len(re.findall(r"^### ch1-b\d+-q1$", text, re.MULTILINE)) == len(DISAGREE)
    assert "### ch1-b5-q1" not in text
    assert text.count("Label A: ") == len(DISAGREE)
    assert text.count("Label B: ") == len(DISAGREE)


def test_candidate_positions_vary_so_neither_marks_the_rules(tmp_path: Path) -> None:
    _counts, out = _compare(tmp_path)
    positions = set()
    for row in _key(out):
        rules_answer = RULES.get(_block_of(row["id"]), "Alice Liddell")
        positions.add("A" if row["A"] == rules_answer else "B")
    assert positions == {"A", "B"}


def test_generic_candidates_show_as_unnamed_people(tmp_path: Path) -> None:
    _counts, out = _compare(tmp_path)
    text = (out / cl.SECOND_LOOK).read_text(encoding="utf-8")
    assert "default_" not in text
    assert "Label A: an unnamed woman" in text or "Label B: an unnamed woman" in text


def test_second_look_is_reproducible(tmp_path: Path) -> None:
    _compare(tmp_path)
    first = (tmp_path / "out" / cl.SECOND_LOOK).read_bytes()
    _compare(tmp_path)
    assert (tmp_path / "out" / cl.SECOND_LOOK).read_bytes() == first


def test_write_requires_an_answer_for_every_disagreement(tmp_path: Path) -> None:
    _counts, out = _compare(tmp_path)
    answers = _answers(out, drop="ch1-b11-q1")
    with pytest.raises(cl.CompareError, match="no second-look answer for: ch1-b11-q1"):
        cl.write_gold(out, answers, _names(tmp_path), tmp_path / "gold" / "pp.yaml")


def test_write_rejects_answers_for_agreements(tmp_path: Path) -> None:
    _counts, out = _compare(tmp_path)
    extra = [{"id": "ch1-b5-q1", "speaker": "A", "uncertain": False, "reason": "x"}]
    answers = _answers(out, extra=extra)
    with pytest.raises(cl.CompareError, match="not disagreements: ch1-b5-q1"):
        cl.write_gold(out, answers, _names(tmp_path), tmp_path / "gold" / "pp.yaml")


def test_write_builds_gold_that_the_eval_loader_reads(tmp_path: Path) -> None:
    _counts, out = _compare(tmp_path)
    gold_out = tmp_path / "gold" / "pride-test.yaml"
    count = cl.write_gold(out, _answers(out), _names(tmp_path), gold_out)
    assert count == 10
    entries, files = load_gold_entries(gold_out.parent)
    assert files == 1
    by_block = {e.block: e for e in entries}
    assert by_block[5].speaker == "Alice Liddell"  # agreement, reviewer label
    assert by_block[10].speaker == "Elizabeth Bennet"  # "Lizzy" canonicalized by names
    assert by_block[7].uncertain is True  # second-look uncertain
    assert by_block[12].speaker == "default_male"  # answered "an unnamed man"
    # the answer builder picks letter B for block 6, so the gold takes that candidate
    assert by_block[6].speaker == next(r["B"] for r in _key(out) if r["id"] == "ch1-b6-q1")
    assert {e.book for e in entries} == {BOOK}
    text = gold_out.read_text(encoding="utf-8")
    assert "a blind LLM reviewer labelled every quote" in text
    assert (
        len(re.findall(r"^  uncertain: true$", text, re.MULTILINE)) == 1
    )  # entries only, not the header


def test_cli_prints_counts_and_write_failure_exits_1(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    args = [
        "compare",
        "--labels-dir", str(_labels(tmp_path)),
        "--script", str(_script(tmp_path)),
        "--cast", str(_cast(tmp_path)),
        "--names", str(_names(tmp_path)),
        "--book", BOOK,
        "--out-dir", str(tmp_path / "out"),
        "--min-quotes", "1",
    ]  # fmt: skip
    assert cl.main(args) == 0
    printed = capsys.readouterr().out
    assert "labels: 10" in printed
    assert "agreements: 2" in printed
    assert "disagreements: 8" in printed
    assert "uncertain labels: 1" in printed
    missing = cl.main(
        [
            "write",
            "--out-dir",
            str(tmp_path / "out"),
            "--second-look-labels",
            str(tmp_path / "nope.yaml"),
            "--names",
            str(_names(tmp_path)),
            "--gold-out",
            str(tmp_path / "gold.yaml"),
        ]  # fmt: skip
    )
    assert missing == 1
    assert "compare_labels failed" in capsys.readouterr().err


def test_padded_ids_are_duplicates_of_the_plain_id(tmp_path: Path) -> None:
    dup = [{"id": "ch01-b5-q1", "speaker": "A", "uncertain": False, "reason": "dup"}]
    with pytest.raises(cl.CompareError, match="is also in"):
        _compare(tmp_path, extra=dup)


def test_labels_must_cover_exactly_the_packet_quotes(tmp_path: Path) -> None:
    _compare(tmp_path)
    labels_dir = tmp_path / "labels"
    path = labels_dir / "labels-01.yaml"
    rows = yaml.safe_load(path.read_text(encoding="utf-8"))
    kept = [row for row in rows if row["id"] != "ch1-b14-q1"]
    path.write_text(yaml.safe_dump(kept, allow_unicode=True, sort_keys=False), encoding="utf-8")
    with pytest.raises(cl.CompareError, match="missing: ch1-b14-q1"):
        cl.compare(
            labels_dir,
            _script(tmp_path),
            _cast(tmp_path),
            _names(tmp_path),
            BOOK,
            tmp_path / "o2",
            min_quotes=1,
        )


def test_labels_outside_the_packet_are_named_as_extra(tmp_path: Path) -> None:
    extra = [{"id": "ch2-b1-q1", "speaker": "Alice Liddell", "uncertain": False, "reason": "x"}]
    with pytest.raises(cl.CompareError, match=r"extra \(not in the packet\): ch2-b1-q1"):
        _compare(tmp_path, extra=extra, min_quotes=10, second_chapter=True)


def test_write_takes_the_names_book_from_the_key_rows(tmp_path: Path) -> None:
    _counts, out = _compare(tmp_path)
    other = tmp_path / "other-names.yaml"
    other.write_text(yaml.safe_dump({"book": "other-book", "names": {}}), encoding="utf-8")
    with pytest.raises(NamesError, match="names are for book 'other-book', not 'test-book'"):
        cl.write_gold(out, _answers(out), other, tmp_path / "gold" / "pp.yaml")


def test_reviewer_is_an_option_for_the_gold_header(tmp_path: Path) -> None:
    _counts, out = _compare(tmp_path)
    default_out = tmp_path / "gold" / "default.yaml"
    cl.write_gold(out, _answers(out), _names(tmp_path), default_out)
    head = default_out.read_text(encoding="utf-8")
    assert "How it was made: a blind LLM reviewer labelled" in head
    named = tmp_path / "gold" / "named.yaml"
    code = cl.main(
        [
            "write",
            "--out-dir",
            str(out),
            "--second-look-labels",
            str(_answers(out)),
            "--names",
            str(_names(tmp_path)),
            "--gold-out",
            str(named),
            "--reviewer",
            "Test Model 1",
        ]  # fmt: skip
    )
    assert code == 0
    text = named.read_text(encoding="utf-8")
    assert "How it was made: Test Model 1 labelled" in text
    assert "blind LLM" not in text
