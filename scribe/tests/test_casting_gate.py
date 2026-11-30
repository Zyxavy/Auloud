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

"""CA2: the D-226 gate compares two ``eval_speakers --json-out`` files.

Checks are exact (fractions, no float rounding): (a) overall accuracy rises
strictly, (b) no book present in both files drops by more than one
percentage point, (c) the "high" confidence bucket's precision does not drop.
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from dev.casting_gate import GateInputError, evaluate_gate, main


def _payload(
    overall: tuple[int, int],
    books: dict[str, tuple[int, int]] | None = None,
    high: tuple[int, int] | None = None,
    fingerprint: str | None = None,
    predictor: str = "test",
) -> dict[str, object]:
    if books is None:
        books = {"a": overall}
    by_confidence = {}
    if high is not None:
        by_confidence["high"] = {"correct": high[0], "total": high[1]}
    payload: dict[str, object] = {
        "predictor": predictor,
        "overall": {"correct": overall[0], "total": overall[1]},
        "by_book": {k: {"correct": c, "total": t} for k, (c, t) in books.items()},
        "by_rule": {},
        "by_confidence": by_confidence,
        "misses": [],
    }
    if fingerprint is not None:
        payload["gold_fingerprint"] = fingerprint
    return payload


def _status(payload_base: dict[str, object], payload_cand: dict[str, object]) -> dict[str, bool]:
    return {c.tag: c.passed for c in evaluate_gate(payload_base, payload_cand)}


def test_all_three_checks_pass() -> None:
    base = _payload((600, 1000), {"a": (300, 500), "b": (300, 500)}, high=(90, 100))
    cand = _payload((620, 1000), {"a": (305, 500), "b": (315, 500)}, high=(92, 100))
    assert _status(base, cand) == {"a": True, "b": True, "c": True, "d": True}


def test_overall_must_rise_strictly() -> None:
    base = _payload((1, 3), high=(90, 100))
    cand = _payload((2, 6), high=(90, 100))  # equal ratio, different totals
    assert _status(base, cand)["a"] is False


def test_book_drop_over_one_point_fails() -> None:
    base = _payload((600, 1000), {"a": (600, 1000)}, high=(90, 100))
    cand = _payload((700, 1000), {"a": (588, 1000)}, high=(90, 100))  # drops 1.2 pp
    assert _status(base, cand)["b"] is False


def test_book_drop_of_exactly_one_point_passes() -> None:
    base = _payload((600, 1000), {"a": (600, 1000)}, high=(90, 100))
    cand = _payload((700, 1000), {"a": (590, 1000)}, high=(90, 100))  # drops 1.0 pp
    assert _status(base, cand)["b"] is True


def test_book_only_in_one_file_is_ignored() -> None:
    base = _payload((600, 1000), {"a": (600, 1000)}, high=(90, 100))
    cand = _payload((700, 1000), {"a": (600, 1000), "c": (1, 100)}, high=(90, 100))
    assert _status(base, cand)["b"] is True


def test_no_common_book_passes_check_b() -> None:
    base = _payload((600, 1000), {"a": (600, 1000)}, high=(90, 100))
    cand = _payload((700, 1000), {"c": (700, 1000)}, high=(90, 100))
    assert _status(base, cand)["b"] is True


def test_high_precision_drop_fails() -> None:
    base = _payload((600, 1000), high=(90, 100))
    cand = _payload((700, 1000), high=(89, 100))
    assert _status(base, cand)["c"] is False


def test_high_precision_equal_ratio_passes() -> None:
    base = _payload((600, 1000), high=(90, 100))
    cand = _payload((700, 1000), high=(180, 200))
    assert _status(base, cand)["c"] is True


def test_candidate_without_high_lines_fails_check_c() -> None:
    base = _payload((600, 1000), high=(90, 100))
    cand = _payload((700, 1000))
    assert _status(base, cand)["c"] is False


def test_main_exit_codes_and_output(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    base_path = tmp_path / "a.json"
    cand_path = tmp_path / "b.json"
    base_path.write_text(json.dumps(_payload((600, 1000), high=(90, 100))), encoding="utf-8")
    cand_path.write_text(json.dumps(_payload((600, 1000), high=(90, 100))), encoding="utf-8")
    assert main(["--baseline", str(base_path), "--candidate", str(cand_path)]) == 1
    out = capsys.readouterr().out
    assert "(a) overall accuracy rises strictly: FAIL" in out
    assert "600/1000" in out
    assert "(c)" in out and "PASS" in out

    cand_path.write_text(json.dumps(_payload((700, 1000), high=(90, 100))), encoding="utf-8")
    assert main(["--baseline", str(base_path), "--candidate", str(cand_path)]) == 0


def test_main_rejects_malformed_or_missing_input(tmp_path: Path) -> None:
    bad = tmp_path / "bad.json"
    bad.write_text(json.dumps({"overall": "x"}), encoding="utf-8")
    good = tmp_path / "good.json"
    good.write_text(json.dumps(_payload((1, 2), high=(1, 2))), encoding="utf-8")
    assert main(["--baseline", str(bad), "--candidate", str(good)]) == 2
    assert main(["--baseline", str(tmp_path / "nope.json"), "--candidate", str(good)]) == 2


def test_same_gold_fails_when_totals_differ() -> None:
    base = _payload((600, 1000), high=(90, 100))
    cand = _payload((700, 1200), {"a": (700, 1200)}, high=(90, 100))
    assert _status(base, cand)["d"] is False


def test_same_gold_names_books_missing_from_each_side() -> None:
    base = _payload((600, 1000), {"a": (300, 500), "b": (300, 500)}, high=(90, 100))
    cand = _payload((700, 1000), {"a": (350, 500), "c": (350, 500)}, high=(90, 100))
    checks = {c.tag: c for c in evaluate_gate(base, cand)}
    assert checks["d"].passed is False
    text = "\n".join(checks["d"].lines)
    assert "missing from candidate: b" in text
    assert "missing from baseline: c" in text


def test_same_gold_passes_when_identical() -> None:
    base = _payload((600, 1000), {"a": (300, 500), "b": (300, 500)}, high=(90, 100))
    cand = _payload((700, 1000), {"a": (350, 500), "b": (350, 500)}, high=(90, 100))
    assert _status(base, cand)["d"] is True


def test_non_dict_by_book_is_input_error(tmp_path: Path) -> None:
    good = _payload((600, 1000), high=(90, 100))
    for bad_books in ([1, 2], "abc"):
        bad = dict(good)
        bad["by_book"] = bad_books
        with pytest.raises(GateInputError):
            evaluate_gate(good, bad)
        with pytest.raises(GateInputError):
            evaluate_gate(bad, good)
        bad_path = tmp_path / "bad.json"
        bad_path.write_text(json.dumps(bad), encoding="utf-8")
        good_path = tmp_path / "good.json"
        good_path.write_text(json.dumps(good), encoding="utf-8")
        assert main(["--baseline", str(good_path), "--candidate", str(bad_path)]) == 2


def test_malformed_book_counts_is_input_error() -> None:
    good = _payload((600, 1000), high=(90, 100))
    bad = dict(good)
    bad["by_book"] = {"a": 5}
    with pytest.raises(GateInputError):
        evaluate_gate(good, bad)


FP_A = "a" * 64
FP_B = "b" * 64


def test_same_gold_fails_on_differing_fingerprint() -> None:
    base = _payload((600, 1000), {"a": (300, 500), "b": (300, 500)}, (90, 100), FP_A)
    cand = _payload((700, 1000), {"a": (350, 500), "b": (350, 500)}, (90, 100), FP_B)
    checks = {c.tag: c for c in evaluate_gate(base, cand)}
    assert checks["d"].passed is False
    text = "\n".join(checks["d"].lines)
    assert FP_A in text and FP_B in text


def test_same_gold_fails_on_differing_predictor() -> None:
    base = _payload((600, 1000), high=(90, 100), fingerprint=FP_A, predictor="baseline")
    cand = _payload((700, 1000), high=(90, 100), fingerprint=FP_A, predictor="resolved rules")
    checks = {c.tag: c for c in evaluate_gate(base, cand)}
    assert checks["d"].passed is False
    text = "\n".join(checks["d"].lines)
    assert "baseline" in text and "resolved rules" in text


def test_same_gold_passes_on_equal_fingerprint_and_predictor() -> None:
    base = _payload((600, 1000), high=(90, 100), fingerprint=FP_A, predictor="resolved")
    cand = _payload((700, 1000), high=(90, 100), fingerprint=FP_A, predictor="resolved")
    assert _status(base, cand)["d"] is True


def test_same_gold_without_fingerprint_notes_it_and_keeps_count_check() -> None:
    base = _payload((600, 1000), {"a": (300, 500), "b": (300, 500)}, high=(90, 100))
    cand = _payload(
        (700, 1000), {"a": (350, 500), "b": (350, 500)}, high=(90, 100), fingerprint=FP_A
    )
    checks = {c.tag: c for c in evaluate_gate(base, cand)}
    assert checks["d"].passed is True
    assert "gold_fingerprint missing" in "\n".join(checks["d"].lines)
    short = _payload((700, 1200), {"a": (350, 600), "b": (350, 600)}, high=(90, 100))
    assert _status(base, short)["d"] is False


def test_main_fails_on_fingerprint_mismatch(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    base_path = tmp_path / "a.json"
    cand_path = tmp_path / "b.json"
    base = _payload((600, 1000), high=(90, 100), fingerprint=FP_A)
    cand = _payload((700, 1000), high=(90, 100), fingerprint=FP_B)
    base_path.write_text(json.dumps(base), encoding="utf-8")
    cand_path.write_text(json.dumps(cand), encoding="utf-8")
    assert main(["--baseline", str(base_path), "--candidate", str(cand_path)]) == 1
    out = capsys.readouterr().out
    assert "(d)" in out and "casting gate: FAIL (d)" in out
    assert FP_A in out and FP_B in out
