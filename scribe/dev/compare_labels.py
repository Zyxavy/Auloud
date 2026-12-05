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

"""Compare blind reviewer labels with the attribution rules (V4 Casting CA7, dev-only).

Run from scribe/. Two phases; the second look never shows which label the rules gave::

    uv run python -m dev.compare_labels compare --labels-dir <dir> --script <script.json>
        --cast <cast.yaml> --names <names.yaml> --book <book-id> --out-dir <dir> [--seed 7]
    uv run python -m dev.compare_labels write --out-dir <dir>
        --second-look-labels <file.yaml> --names <names.yaml> --gold-out <gold.yaml>

`compare` joins each label to the rules' answer for the same quote (the
`--predictor resolved` path, via :func:`dev.make_gold_prelabels.collect_labeled`) and
writes three files into `out-dir`:

* `agreements.yaml`: gold-ready entries where the reviewer and the rules name the same
  speaker (casefolded, after the names map). `uncertain` only when the reviewer set it.
* `second-look.md`: the CA5 packet layout for the disagreements. Each quote lists
  "Label A" and "Label B"; their order is drawn from `random.Random(seed)`.
* `second-look-key.yaml`: which candidate is A and which is B. Keep it out of the packet.

`write` turns the second-look answers (A, B, or a name) into gold entries. Every
disagreement needs exactly one answer.
"""

from __future__ import annotations

import argparse
import random
import re
import sys
from dataclasses import dataclass
from pathlib import Path

import yaml

# Dev script: make the scribe/ tree importable so `dev.*` and `text.*` resolve when run
# as `uv run python -m dev.compare_labels`.
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from dev import make_review_packet as mrp  # noqa: E402
from dev.eval_speakers import validate_raw_entries  # noqa: E402
from dev.make_gold_prelabels import collect_labeled  # noqa: E402
from dev.real_contexts import contexts_from_script  # noqa: E402
from dev.speaker_names import NamesError, canonicalize, display_name, load_names  # noqa: E402
from text.cast import read_cast  # noqa: E402

AGREEMENTS = "agreements.yaml"
SECOND_LOOK = "second-look.md"
SECOND_LOOK_KEY = "second-look-key.yaml"
DEFAULT_SEED = 7
DEFAULT_MIN_QUOTES = 150  # the packet size make_review_packet uses by default
DEFAULT_REVIEWER = "a blind LLM reviewer"

SECOND_LOOK_NOTE = """## Second look (this packet only)

Each quote below has two candidate answers, shown as Label A and Label B. Either label
can be right, or neither. Decide from the words inside [[ ]] and their context, as above.

Answer with the same YAML list, one item per id, with the same four keys (id, speaker,
uncertain, reason). For speaker, write A or B when that label names the speaker. When
neither label is right, write the speaker's canonical full name, as above.
"""

GOLD_HEADER = """# Speaker gold for {book}, chapters {low}-{high} (V4 Casting CA7).
# How it was made: {reviewer} labelled every quote from packets that
# showed no rule prediction. Where the reviewer and the attribution rules named the same
# speaker, the reviewer's label is kept. Each disagreement got a second look: the reviewer
# chose between two candidate answers in random order (A, B, or a name), and that answer is kept.
# uncertain: true only when the reviewer said the text does not settle the speaker.
"""


class CompareError(ValueError):
    """A label, second-look answer or input file does not fit the comparison."""


@dataclass(frozen=True)
class CompareCounts:
    labels: int
    agreements: int
    disagreements: int
    uncertain: int


@dataclass(frozen=True)
class Answer:
    """One reviewer item: a label from `labels-NN.yaml` or a second-look answer."""

    id: str
    speaker: str
    uncertain: bool
    reason: str


def _read_yaml(path: Path) -> object:
    try:
        return yaml.safe_load(path.read_text(encoding="utf-8"))
    except yaml.YAMLError as exc:
        raise CompareError(f"{path.name}: invalid YAML ({exc})") from exc


def _parse_answers(raw: object, source: str) -> list[Answer]:
    if not isinstance(raw, list):
        raise CompareError(f"{source}: must be a YAML list of items")
    answers: list[Answer] = []
    for index, row in enumerate(raw, start=1):
        where = f"{source} item #{index}"
        if not isinstance(row, dict):
            raise CompareError(f"{where}: must be a mapping")
        for key in ("id", "speaker"):
            if not isinstance(row.get(key), str) or not row[key].strip():
                raise CompareError(f"{where}: {key!r} must be a non-empty string")
        if not isinstance(row.get("reason"), str):
            raise CompareError(f"{where}: 'reason' must be a string")
        if not isinstance(row.get("uncertain"), bool):
            raise CompareError(f"{where}: 'uncertain' must be true or false")
        try:
            anchor = mrp.parse_id(row["id"])
        except ValueError as exc:
            raise CompareError(f"{where}: {exc}") from exc
        answers.append(
            Answer(
                mrp.make_id(*anchor),
                row["speaker"].strip(),
                row["uncertain"],
                row["reason"],
            )
        )
    return answers


def read_labels(labels_dir: Path) -> list[Answer]:
    """Every `labels-*.yaml` in `labels_dir`; an id that appears twice is an error."""
    files = sorted(labels_dir.glob("labels-*.yaml"))
    if not files:
        raise CompareError(f"no labels-*.yaml files in {labels_dir}")
    labels: list[Answer] = []
    seen: dict[str, str] = {}
    for path in files:
        for answer in _parse_answers(_read_yaml(path), path.name):
            if answer.id in seen:
                raise CompareError(f"{path.name}: id {answer.id} is also in {seen[answer.id]}")
            seen[answer.id] = path.name
            labels.append(answer)
    return labels


def _gold_row(
    book: str, anchor: tuple[int, int, int], excerpt: str, speaker: str, uncertain: bool
) -> dict:
    """A gold entry in file layout; `uncertain` is written only when true."""
    row: dict[str, object] = {
        "book": book,
        "chapter": anchor[0],
        "block": anchor[1],
        "quote": anchor[2],
        "excerpt": excerpt,
        "speaker": speaker,
    }
    if uncertain:
        row["uncertain"] = True
    return row


def _order(row: dict) -> tuple[int, int, int]:
    return (row["chapter"], row["block"], row["quote"])


def compare(
    labels_dir: Path | str,
    script: Path | str,
    cast_path: Path | str,
    names_path: Path | str,
    book: str,
    out_dir: Path | str,
    seed: int = DEFAULT_SEED,
    min_quotes: int = DEFAULT_MIN_QUOTES,
) -> CompareCounts:
    """Join the labels to the rules and write agreements, the second look and its key."""
    names = load_names(names_path, book=book)
    cast = read_cast(cast_path)
    rules = {(r["chapter"], r["block"], r["quote"]): r for r in collect_labeled(script, book, cast)}
    contexts = {(c.chapter, c.block, c.quote): c for c in contexts_from_script(script, book=book)}
    labels = read_labels(Path(labels_dir))

    agreed: list[dict] = []
    open_rows: list[tuple[tuple[int, int, int], Answer, str, str, dict]] = []
    for label in labels:
        anchor = mrp.parse_id(label.id)
        record = rules.get(anchor)
        if record is None:
            raise CompareError(f"label {label.id} is not in the script for book {book!r}")
        reviewer = canonicalize(label.speaker, names)
        predicted = canonicalize(record["speaker"], names)
        if reviewer.casefold() == predicted.casefold():
            agreed.append(_gold_row(book, anchor, record["excerpt"], reviewer, label.uncertain))
        else:
            open_rows.append((anchor, label, reviewer, predicted, record))
    packet_ids = {
        (c.chapter, c.block, c.quote)
        for c in mrp.select_quotes(list(contexts.values()), min_quotes)
    }
    label_ids = {mrp.parse_id(label.id) for label in labels}
    problems = []
    if packet_ids - label_ids:
        problems.append(
            "missing: " + ", ".join(mrp.make_id(*a) for a in sorted(packet_ids - label_ids))
        )
    if label_ids - packet_ids:
        problems.append(
            "extra (not in the packet): "
            + ", ".join(mrp.make_id(*a) for a in sorted(label_ids - packet_ids))
        )
    if problems:
        raise CompareError("labels do not match the packet quotes; " + "; ".join(problems))
    agreed.sort(key=_order)
    open_rows.sort(key=lambda row: row[0])

    rng = random.Random(seed)
    key_rows: list[dict] = []
    notes: dict[tuple[int, int, int], tuple[str, ...]] = {}
    for anchor, label, reviewer, predicted, record in open_rows:
        pair = [reviewer, predicted]
        rng.shuffle(pair)
        key_rows.append(
            {
                "id": label.id,
                "book": book,
                "chapter": anchor[0],
                "block": anchor[1],
                "quote": anchor[2],
                "excerpt": record["excerpt"],
                "A": pair[0],
                "B": pair[1],
            }
        )
        notes[anchor] = (
            f"Label A: {display_name(pair[0])}",
            f"Label B: {display_name(pair[1])}",
        )
    sections = mrp.quote_sections(
        script, list(contexts.values()), [contexts[row[0]] for row in open_rows], notes
    )
    review = mrp.REVIEW_PATH.read_text(encoding="utf-8") + "\n" + SECOND_LOOK_NOTE
    packet = mrp.render_packet(
        "Second-look review packet", book, mrp.cast_names(cast), review, sections
    )

    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    dump = {"sort_keys": False, "allow_unicode": True, "width": 10_000}
    (out / AGREEMENTS).write_text(
        "# Reviewer and rules agree (after the names map). Gold-ready; write adds second looks.\n"
        + yaml.safe_dump(agreed, **dump),
        encoding="utf-8",
    )
    (out / SECOND_LOOK_KEY).write_text(
        "# Which candidate is Label A and which is Label B. Keep this file out of the packet.\n"
        + yaml.safe_dump(key_rows, **dump),
        encoding="utf-8",
    )
    (out / SECOND_LOOK).write_text(packet, encoding="utf-8")
    return CompareCounts(
        labels=len(labels),
        agreements=len(agreed),
        disagreements=len(open_rows),
        uncertain=sum(1 for label in labels if label.uncertain),
    )


def _second_look_speaker(raw: str, row: dict, names: dict[str, str]) -> str:
    """A or B picks that candidate from the key; anything else is a name, canonicalized."""
    match = re.fullmatch(r"(?:label\s+)?([ab])", raw.strip(), re.IGNORECASE)
    if match:
        return row[match.group(1).upper()]
    return canonicalize(raw, names)


def write_gold(
    out_dir: Path | str,
    second_look_labels: Path | str,
    names_path: Path | str,
    gold_out: Path | str,
    reviewer: str = DEFAULT_REVIEWER,
) -> int:
    """Combine agreements with the second-look answers into the gold YAML; return its size."""
    out = Path(out_dir)
    key_rows = _read_yaml(out / SECOND_LOOK_KEY)
    agreed = _read_yaml(out / AGREEMENTS)
    if not isinstance(key_rows, list) or not isinstance(agreed, list):
        raise CompareError("agreements or second-look key is not a YAML list (run compare first)")
    books = {row["book"] for row in [*key_rows, *agreed]}
    if len(books) != 1:
        raise CompareError(f"gold rows must name one book, found: {sorted(books)}")
    book = books.pop()
    answers_path = Path(second_look_labels)
    answers: dict[str, Answer] = {}
    for answer in _parse_answers(_read_yaml(answers_path), answers_path.name):
        if answer.id in answers:
            raise CompareError(f"second-look answers give {answer.id} twice")
        answers[answer.id] = answer
    by_id = {row["id"]: row for row in key_rows}
    missing = sorted(set(by_id) - set(answers))
    if missing:
        raise CompareError("no second-look answer for: " + ", ".join(missing))
    extra = sorted(set(answers) - set(by_id))
    if extra:
        raise CompareError("answers for ids that are not disagreements: " + ", ".join(extra))

    names = load_names(names_path, book=book)
    second = [
        _gold_row(
            row["book"],
            (row["chapter"], row["block"], row["quote"]),
            row["excerpt"],
            _second_look_speaker(answers[qid].speaker, row, names),
            answers[qid].uncertain,
        )
        for qid, row in by_id.items()
    ]
    gold = sorted([*agreed, *second], key=_order)
    if not gold:
        raise CompareError("no gold entries to write")
    if not reviewer.strip() or "\n" in reviewer:
        raise CompareError("--reviewer must be one line of text")
    chapters = [row["chapter"] for row in gold]
    header = GOLD_HEADER.format(
        book=book, reviewer=reviewer.strip(), low=min(chapters), high=max(chapters)
    )
    gold_path = Path(gold_out)
    validate_raw_entries(gold, gold_path.name)
    gold_path.parent.mkdir(parents=True, exist_ok=True)
    gold_path.write_text(
        header + yaml.safe_dump(gold, sort_keys=False, allow_unicode=True, width=10_000),
        encoding="utf-8",
    )
    return len(gold)


def main(argv: list[str] | None = None) -> int:
    """Run `compare` or `write` and print the counts; exit 1 on any error."""
    parser = argparse.ArgumentParser(description="Compare blind speaker labels with the rules.")
    sub = parser.add_subparsers(dest="command", required=True)
    cmp_p = sub.add_parser(
        "compare", help="join labels to the rules; write agreements and the second look"
    )
    cmp_p.add_argument("--labels-dir", type=Path, required=True, help="folder with labels-NN.yaml")
    cmp_p.add_argument("--script", type=Path, required=True, help="draft script.json")
    cmp_p.add_argument("--cast", type=Path, required=True, help="cast.yaml to resolve with")
    cmp_p.add_argument("--names", type=Path, required=True, help="names map YAML for --book")
    cmp_p.add_argument("--book", required=True, help="book id (the names map must name it)")
    cmp_p.add_argument("--out-dir", type=Path, required=True, help="where the three files go")
    cmp_p.add_argument(
        "--seed", type=int, default=DEFAULT_SEED, help="candidate shuffle seed (default 7)"
    )
    cmp_p.add_argument(
        "--min-quotes",
        type=int,
        default=DEFAULT_MIN_QUOTES,
        help="packet size: whole chapters to this many quotes (default 150)",
    )
    wr_p = sub.add_parser("write", help="combine agreements with the second-look answers into gold")
    wr_p.add_argument("--out-dir", type=Path, required=True, help="the compare output folder")
    wr_p.add_argument(
        "--second-look-labels", type=Path, required=True, help="second-look answers YAML"
    )
    wr_p.add_argument("--names", type=Path, required=True, help="names map YAML")
    wr_p.add_argument("--gold-out", type=Path, required=True, help="gold YAML to write")
    wr_p.add_argument(
        "--reviewer",
        default=DEFAULT_REVIEWER,
        help="reviewer description for the gold header (default: 'a blind LLM reviewer')",
    )
    args = parser.parse_args(argv)
    try:
        if args.command == "compare":
            counts = compare(
                args.labels_dir,
                args.script,
                args.cast,
                args.names,
                args.book,
                args.out_dir,
                seed=args.seed,
                min_quotes=args.min_quotes,
            )
            print(f"labels: {counts.labels}")
            print(f"agreements: {counts.agreements}")
            print(
                f"disagreements: {counts.disagreements} (second look: {args.out_dir / SECOND_LOOK})"
            )
            print(f"uncertain labels: {counts.uncertain}")
        else:
            total = write_gold(
                args.out_dir,
                args.second_look_labels,
                args.names,
                args.gold_out,
                reviewer=args.reviewer,
            )
            print(f"wrote {total} gold entries to {args.gold_out}")
    except (CompareError, NamesError, ValueError, OSError, KeyError) as exc:
        print(f"compare_labels failed: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
