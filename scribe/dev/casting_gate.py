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

"""D-226 acceptance gate for attribution rule changes (dev-only).

Compares two score files written by ``dev.eval_speakers --json-out``::

    uv run python -m dev.casting_gate --baseline a.json --candidate b.json

Checks (all exact, computed with fractions):

- (a) overall accuracy rises strictly;
- (b) no book present in both files drops by more than one percentage point;
- (c) precision of the "high" confidence bucket does not drop;
- (d) both files score the same gold: equal overall line totals, the same set of
  book labels (missing books are named), the same ``predictor``, and, when both
  files carry one, the same ``gold_fingerprint`` (a file without it gets a note).

Exit 0 when every check passes, 1 when any fails, 2 when an input file is
unreadable or not a score file. The library never imports this module.
"""

from __future__ import annotations

import argparse
import json
import sys
from dataclasses import dataclass
from fractions import Fraction
from pathlib import Path

#: Largest allowed per-book accuracy drop, in accuracy units (1 percentage point).
MAX_BOOK_DROP = Fraction(1, 100)


class GateInputError(ValueError):
    """A score file is missing a section or holds a malformed count."""


@dataclass(frozen=True)
class Check:
    """One gate check: its tag, title, verdict and the numbers behind it."""

    tag: str
    title: str
    passed: bool
    lines: tuple[str, ...]


def _counts(obj: object, where: str) -> tuple[int, int]:
    """Read one ``{correct, total}`` mapping; reject anything else."""
    if not isinstance(obj, dict):
        raise GateInputError(f"{where}: expected a {{correct, total}} mapping")
    correct, total = obj.get("correct"), obj.get("total")
    for name, value in (("correct", correct), ("total", total)):
        if not isinstance(value, int) or isinstance(value, bool) or value < 0:
            raise GateInputError(f"{where}: {name!r} must be a non-negative int")
    if correct > total:
        raise GateInputError(f"{where}: correct exceeds total")
    return correct, total


def _section(payload: object, key: str, source: str) -> object:
    if not isinstance(payload, dict) or key not in payload:
        raise GateInputError(f"{source}: missing {key!r} (write it with --json-out)")
    return payload[key]


def _books(payload: dict, source: str) -> dict[str, tuple[int, int]]:
    """Every book's counts, validated up front (a bad book fails the gate, not a traceback)."""
    books = _section(payload, "by_book", source)
    if not isinstance(books, dict):
        raise GateInputError(f"{source}: 'by_book' must be a mapping")
    return {name: _counts(obj, f"{source} book {name!r}") for name, obj in books.items()}


def _ratio(counts: tuple[int, int]) -> Fraction | None:
    correct, total = counts
    return None if total == 0 else Fraction(correct, total)


def _show(counts: tuple[int, int]) -> str:
    correct, total = counts
    if total == 0:
        return f"{correct}/{total} = n/a"
    return f"{correct}/{total} = {100.0 * correct / total:.1f}%"


def _label(book: str) -> str:
    return book or "(unlabelled)"


def _verdict(passed: bool) -> str:
    return "PASS" if passed else "FAIL"


def _check_overall(base: dict, cand: dict) -> Check:
    before = _counts(_section(base, "overall", "baseline"), "baseline overall")
    after = _counts(_section(cand, "overall", "candidate"), "candidate overall")
    rb, rc = _ratio(before), _ratio(after)
    lines = (f"baseline {_show(before)}", f"candidate {_show(after)}")
    if rb is None or rc is None:
        return Check("a", "overall accuracy rises strictly", False, (*lines, "no certain lines"))
    return Check("a", "overall accuracy rises strictly", rc > rb, lines)


def _check_books(base: dict, cand: dict) -> Check:
    base_books = _books(base, "baseline")
    cand_books = _books(cand, "candidate")
    common = sorted(set(base_books) & set(cand_books))
    title = f"no book drops by more than {float(MAX_BOOK_DROP) * 100:.1f} pp"
    if not common:
        return Check("b", title, True, ("no book appears in both files",))
    lines: list[str] = []
    passed = True
    for book in common:
        before, after = base_books[book], cand_books[book]
        rb, rc = _ratio(before), _ratio(after)
        if rb is None or rc is None:
            lines.append(
                f"{_label(book)}: baseline {_show(before)}, candidate {_show(after)}: skipped"
            )
            continue
        change = rc - rb
        ok = -change <= MAX_BOOK_DROP
        passed = passed and ok
        lines.append(
            f"{_label(book)}: baseline {_show(before)}, candidate {_show(after)}, "
            f"change {float(change) * 100:+.1f} pp: {_verdict(ok)}"
        )
    return Check("b", title, passed, tuple(lines))


def _high(payload: dict, source: str) -> tuple[int, int]:
    buckets = _section(payload, "by_confidence", source)
    if not isinstance(buckets, dict):
        raise GateInputError(f"{source}: 'by_confidence' must be a mapping")
    return _counts(buckets.get("high", {"correct": 0, "total": 0}), f"{source} high")


def _check_high(base: dict, cand: dict) -> Check:
    before = _high(base, "baseline")
    after = _high(cand, "candidate")
    title = "high-confidence precision does not drop"
    lines = (f"baseline {_show(before)}", f"candidate {_show(after)}")
    rb, rc = _ratio(before), _ratio(after)
    if rb is None:
        return Check("c", title, True, (*lines, "baseline has no high-confidence lines"))
    if rc is None:
        return Check("c", title, False, (*lines, "candidate has no high-confidence lines"))
    return Check("c", title, rc >= rb, lines)


def _fingerprint(payload: dict, source: str) -> str | None:
    """The ``gold_fingerprint`` string, or None when the file predates it."""
    value = payload.get("gold_fingerprint")
    if value is not None and (not isinstance(value, str) or not value):
        raise GateInputError(f"{source}: 'gold_fingerprint' must be a non-empty string")
    return value


def _check_same_gold(base: dict, cand: dict) -> Check:
    before = _counts(_section(base, "overall", "baseline"), "baseline overall")
    after = _counts(_section(cand, "overall", "candidate"), "candidate overall")
    base_keys = set(_books(base, "baseline"))
    cand_keys = set(_books(cand, "candidate"))
    missing_from_candidate = sorted(base_keys - cand_keys)
    missing_from_baseline = sorted(cand_keys - base_keys)
    base_fp = _fingerprint(base, "baseline")
    cand_fp = _fingerprint(cand, "candidate")
    base_pred, cand_pred = base.get("predictor"), cand.get("predictor")

    def _names(books: list[str]) -> str:
        return ", ".join(_label(b) for b in books) if books else "none"

    counts_same = before[1] == after[1] and not missing_from_candidate and not missing_from_baseline
    predictor_same = base_pred == cand_pred
    lines = [
        f"overall lines: baseline {before[1]}, candidate {after[1]}",
        f"missing from candidate: {_names(missing_from_candidate)}",
        f"missing from baseline: {_names(missing_from_baseline)}",
        f"predictor: baseline {base_pred!r}, candidate {cand_pred!r}: {_verdict(predictor_same)}",
    ]
    if base_fp is None or cand_fp is None:
        absent = " and ".join(
            side for side, fp in (("baseline", base_fp), ("candidate", cand_fp)) if fp is None
        )
        lines.append(
            f"gold_fingerprint missing from {absent}: fingerprint not compared "
            "(rerun eval_speakers with --json-out)"
        )
        fingerprint_same = True
    else:
        fingerprint_same = base_fp == cand_fp
        lines.append(
            f"gold_fingerprint: baseline {base_fp}, candidate {cand_fp}: "
            f"{_verdict(fingerprint_same)}"
        )
    title = "both files score the same gold (fingerprint, predictor, line totals and book labels)"
    same = counts_same and predictor_same and fingerprint_same
    return Check("d", title, same, tuple(lines))


def evaluate_gate(baseline: dict, candidate: dict) -> list[Check]:
    """Run the D-226 checks (a-c) and the same-gold check (d) over two parsed score files."""
    return [
        _check_overall(baseline, candidate),
        _check_books(baseline, candidate),
        _check_high(baseline, candidate),
        _check_same_gold(baseline, candidate),
    ]


def _load(path: Path) -> dict:
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        raise GateInputError(f"{path}: cannot read score file ({exc})") from exc


def main(argv: list[str] | None = None) -> int:
    """Print each check with both numbers; exit 1 if any check fails."""
    parser = argparse.ArgumentParser(description="D-226 gate: compare two eval score files.")
    parser.add_argument("--baseline", type=Path, required=True, help="scores before the change")
    parser.add_argument("--candidate", type=Path, required=True, help="scores after the change")
    args = parser.parse_args(argv)
    try:
        checks = evaluate_gate(_load(args.baseline), _load(args.candidate))
    except GateInputError as exc:
        print(f"casting gate: {exc}", file=sys.stderr)
        return 2
    for check in checks:
        print(f"({check.tag}) {check.title}: {_verdict(check.passed)}")
        for line in check.lines:
            print(f"    {line}")
    failed = [check.tag for check in checks if not check.passed]
    if failed:
        print(f"casting gate: FAIL ({', '.join(failed)})")
        return 1
    print("casting gate: PASS")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
