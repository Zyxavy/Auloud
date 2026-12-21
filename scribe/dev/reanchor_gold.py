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

"""Re-anchor speaker gold onto a new draft script.json (dev-only, V4 Casting CA3).

Problem: the Crime and Punishment gold anchors (book, chapter, block, quote)
to an old local EPUB. The Standard Ebooks draft numbers chapters differently
(front matter), so the anchors are stale while the excerpts and speakers
still hold. This script finds each entry's excerpt among the new draft's
dialogue quotes (enumerated by dev.real_contexts.contexts_from_script, the
same enumeration the pre-label and eval tools use) and rewrites only the
chapter, block and quote fields of entries with exactly one match.

Matching: both sides are folded with normalize (straight and curly quotes,
hyphen and en/em dashes, a hyphen between two words, spaces around a dash,
zero-width characters, ellipses written as "..." or the ellipsis character,
trailing periods and quote marks). The excerpt must be contained in the new
quote text, so a documentary prefix still matches.

Outcomes, each written to the report (never to the new gold file):
- NO MATCH: zero matches; the closest quotes (difflib ratio) are listed.
- MULTIPLE: several matches; every candidate is listed.
- COLLISION: two or more kept entries land on the same new anchor (for
  example two excerpts that are halves of one quote). Every member is listed.
- DROPPED: a resolution says drop; the reason is listed.
- REVIEW: a kept entry whose excerpt does not start at the start of its quote
  or covers under 60 percent of it. These stay in the output; a human checks them.

Resolutions (optional --resolutions YAML list, one item per decision):
  selector: excerpt_prefix (normalized prefix of the old excerpt) or
            old_chapter / old_block / old_quote (the old anchor)
  action:   anchor (write the entry at chapter / block / quote) or drop
  reason:   required text, printed in the report
A resolution must select exactly one gold entry. An anchor resolution still
goes through the collision check and the speaker check, and must name a
quote that exists in the script.

speaker, surface, uncertain, book and excerpt are copied from the old entry,
never changed. The leading comment header and the per-entry "# machine:"
comment lines are kept.

Dev-only: the library (text/) never imports this module.
"""

from __future__ import annotations

import argparse
import difflib
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path

import yaml

# Dev script: make the scribe/ tree importable so dev.* resolves when run as
# "uv run python -m dev.reanchor_gold" (mirrors make_gold_prelabels.py).
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from dev.real_contexts import contexts_from_script  # noqa: E402

_FOLD = str.maketrans(
    {
        0x201C: '"',
        0x201D: '"',
        0x201E: '"',
        0x201F: '"',
        0x2018: "'",
        0x2019: "'",
        0x201A: "'",
        0x201B: "'",
        0x2010: "-",
        0x2011: "-",
        0x2012: "-",
        0x2013: "-",
        0x2014: "-",
        0x2015: "-",
        0x2212: "-",
        0x2026: "...",
        0x00AD: None,
        0x200B: None,
        0x200C: None,
        0x200D: None,
        0x2060: None,
        0xFEFF: None,
    }
)
_SPACE = re.compile(r"\s+")
# Two or more dots, with any spaces among them, read as one ellipsis.
_ELLIPSIS = re.compile(r"[\s.]*\.[\s.]*\.[\s.]*")
_WORD_DASH = re.compile(r"(?<=\w)\s*-\s*(?=\w)")
_MACHINE = "# machine:"
_ACTIONS = ("anchor", "drop")
_REVIEW_COVERAGE = 0.6


def normalize(text: str) -> str:
    """Fold quote marks, dashes, ellipses, whitespace and trailing punctuation."""
    folded = _SPACE.sub(" ", text.translate(_FOLD))
    folded = _WORD_DASH.sub("", _ELLIPSIS.sub("...", folded)).strip()
    return folded.rstrip(". \"'")


def find_matches(excerpt: str, quotes: list) -> list:
    """Quotes whose normalized text contains the normalized excerpt."""
    needle = normalize(excerpt)
    if not needle:
        return []
    return [q for q in quotes if needle in normalize(q.full_quote)]


def closest(excerpt: str, quotes: list, n: int = 3) -> list[tuple[float, object]]:
    """The n quotes most similar to the excerpt (difflib ratio, best first)."""
    needle = normalize(excerpt)
    scored = [
        (difflib.SequenceMatcher(None, needle, normalize(q.full_quote)).ratio(), q) for q in quotes
    ]
    scored.sort(key=lambda pair: (-pair[0], pair[1].chapter, pair[1].block, pair[1].quote))
    return scored[:n]


def _fit(excerpt: str, quote_text: str) -> tuple[int, float]:
    """(offset, coverage) of the excerpt inside the quote, leading quote marks ignored."""
    needle = normalize(excerpt).lstrip("\"'")
    hay = normalize(quote_text).lstrip("\"'")
    coverage = len(needle) / len(hay) if hay else 0.0
    return hay.find(needle), coverage


def load_gold(path: Path | str) -> tuple[list[str], list[dict], list[str | None]]:
    """Return (header lines, entries, per-entry machine comment or None).

    The header is every line before the first entry, minus the "# machine:"
    comment that sits directly above that entry (it belongs to the entry).
    """
    lines = Path(path).read_text(encoding="utf-8").split("\n")
    starts = [i for i, line in enumerate(lines) if line.startswith("- ")]
    entries = yaml.safe_load("\n".join(lines))
    if not isinstance(entries, list) or len(entries) != len(starts):
        raise ValueError(f"{path}: expected a top-level YAML list of entries")
    machines = [
        lines[i - 1] if i > 0 and lines[i - 1].startswith(_MACHINE) else None for i in starts
    ]
    header_end = (starts[0] - (1 if machines[0] else 0)) if starts else len(lines)
    return lines[:header_end], entries, machines


def _is_int(value: object) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def load_resolutions(path: Path | str) -> list[dict]:
    """Read and validate the resolutions YAML list (ValueError on any bad item)."""
    raw = yaml.safe_load(Path(path).read_text(encoding="utf-8")) or []
    if not isinstance(raw, list):
        raise ValueError(f"{path}: expected a YAML list of resolutions")
    for res in raw:
        if not isinstance(res, dict) or res.get("action") not in _ACTIONS:
            raise ValueError(f"{path}: each resolution needs action anchor or drop: {res}")
        if not str(res.get("reason", "")).strip():
            raise ValueError(f"{path}: each resolution needs a reason: {res}")
        if "excerpt_prefix" in res:
            if not isinstance(res["excerpt_prefix"], str) or not res["excerpt_prefix"].strip():
                raise ValueError(f"{path}: excerpt_prefix must be a non-empty string: {res}")
        elif not all(_is_int(res.get(k)) for k in ("old_chapter", "old_block", "old_quote")):
            raise ValueError(
                f"{path}: give excerpt_prefix or old_chapter/old_block/old_quote: {res}"
            )
        if res["action"] == "anchor" and not all(
            _is_int(res.get(k)) for k in ("chapter", "block", "quote")
        ):
            raise ValueError(f"{path}: anchor needs integer chapter, block and quote: {res}")
    return raw


def _selects(res: dict, old: dict) -> bool:
    if "excerpt_prefix" in res:
        return normalize(old["excerpt"]).startswith(normalize(res["excerpt_prefix"]))
    return (old["chapter"], old["block"], old["quote"]) == (
        res["old_chapter"],
        res["old_block"],
        res["old_quote"],
    )


def _pick(entries: list[dict], resolutions: list[dict]) -> list[dict | None]:
    """The one resolution for each gold entry (None where there is none)."""
    chosen: list[dict | None] = [None] * len(entries)
    for res in resolutions:
        hits = [i for i, old in enumerate(entries) if _selects(res, old)]
        if len(hits) != 1:
            raise ValueError(f"resolution {res} selects {len(hits)} gold entries, expected 1")
        if chosen[hits[0]] is not None:
            raise ValueError(f"two resolutions select the same gold entry: {res}")
        chosen[hits[0]] = res
    return chosen


def _anchor_key(entry: dict) -> tuple[int, int, int]:
    return (entry["chapter"], entry["block"], entry["quote"])


@dataclass
class Outcome:
    kept: list = field(default_factory=list)  # (old, new, machine)
    missing: list = field(default_factory=list)  # (old, closest quotes)
    multiple: list = field(default_factory=list)  # (old, candidate quotes)
    collisions: list = field(default_factory=list)  # groups of (old, new) on one anchor
    dropped: list = field(default_factory=list)  # (old, reason)
    review: list = field(default_factory=list)  # (new, quote, offset, coverage)


def reanchor(
    entries: list[dict], machines: list, quotes: list, resolutions: list[dict] = ()
) -> Outcome:
    """Match every gold entry, apply resolutions, then check collisions and review flags."""
    by_key = {(q.chapter, q.block, q.quote): q for q in quotes}
    chosen = _pick(entries, list(resolutions))
    out = Outcome()
    for old, machine, res in zip(entries, machines, chosen):
        if res is not None and res["action"] == "drop":
            out.dropped.append((old, res["reason"]))
            continue
        if res is not None:
            key = (res["chapter"], res["block"], res["quote"])
            if key not in by_key:
                raise ValueError(f"resolution anchor {key} is not a quote in the script")
            out.kept.append(
                (old, {**old, "chapter": key[0], "block": key[1], "quote": key[2]}, machine)
            )
            continue
        hits = find_matches(old["excerpt"], quotes)
        if len(hits) == 1:
            hit = hits[0]
            new = {**old, "chapter": hit.chapter, "block": hit.block, "quote": hit.quote}
            out.kept.append((old, new, machine))
        elif not hits:
            out.missing.append((old, closest(old["excerpt"], quotes)))
        else:
            out.multiple.append((old, hits))

    groups: dict[tuple, list] = {}
    for old, new, _ in out.kept:
        groups.setdefault(_anchor_key(new), []).append((old, new))
    colliding = {key for key, members in groups.items() if len(members) > 1}
    out.collisions = [groups[key] for key in sorted(colliding)]
    out.kept = [item for item in out.kept if _anchor_key(item[1]) not in colliding]

    for _, new, _ in out.kept:
        quote = by_key[_anchor_key(new)]
        offset, coverage = _fit(new["excerpt"], quote.full_quote)
        if offset != 0 or coverage < _REVIEW_COVERAGE:
            out.review.append((new, quote, offset, coverage))
    return out


def render_gold(header: list[str], kept: list[tuple[dict, str | None]]) -> str:
    """Header, then each kept entry (with its machine comment) as a YAML list item."""
    chunks = list(header)
    for entry, machine in kept:
        if machine:
            chunks.append(machine)
        chunks.append(
            yaml.safe_dump([entry], sort_keys=True, allow_unicode=True, width=10**9).rstrip("\n")
        )
    return "\n".join(chunks) + "\n"


def check_speakers(old_entries: list[dict], new_entries: list[dict]) -> list[str]:
    """Each new entry's speaker must be byte-identical to an old entry with the same excerpt."""
    by_excerpt: dict[str, set[bytes]] = {}
    for old in old_entries:
        by_excerpt.setdefault(old["excerpt"], set()).add(old["speaker"].encode("utf-8"))
    problems = []
    for new in new_entries:
        allowed = by_excerpt.get(new["excerpt"], set())
        if new["speaker"].encode("utf-8") not in allowed:
            problems.append(
                f"chapter {new['chapter']} block {new['block']} quote {new['quote']}: "
                f"speaker {new['speaker']!r} differs from the old entry with the same excerpt"
            )
    return problems


def _anchor(item: dict | object) -> str:
    if isinstance(item, dict):
        return f"chapter {item['chapter']} block {item['block']} quote {item['quote']}"
    return f"chapter {item.chapter} block {item.block} quote {item.quote}"


def format_report(gold: Path, script: Path, total: int, counts: str, out: Outcome) -> str:
    lines = [f"reanchor report: {gold} against {script}", f"script quotes: {total}", counts, ""]
    for old, near in out.missing:
        lines.append(f"NO MATCH  old {_anchor(old)}  speaker={old['speaker']!r}")
        lines.append(f"  excerpt: {old['excerpt']}")
        lines.append("  closest:")
        lines.extend(f"    {ratio:.2f}  {_anchor(q)}: {q.full_quote}" for ratio, q in near)
        lines.append("")
    for old, hits in out.multiple:
        lines.append(f"MULTIPLE  old {_anchor(old)}  speaker={old['speaker']!r}")
        lines.append(f"  excerpt: {old['excerpt']}")
        lines.append("  candidates:")
        lines.extend(f"    {_anchor(q)}: {q.full_quote}" for q in hits)
        lines.append("")
    for group in out.collisions:
        lines.append(f"COLLISION  {len(group)} entries would land on {_anchor(group[0][1])}")
        for old, _ in group:
            lines.append(
                f"  old {_anchor(old)}  speaker={old['speaker']!r}  excerpt: {old['excerpt']}"
            )
        lines.append("")
    for new, quote, offset, coverage in out.review:
        lines.append(f"REVIEW  new {_anchor(new)}  speaker={new['speaker']!r}")
        lines.append(f"  excerpt: {new['excerpt']}")
        lines.append(f"  starts at offset {offset}, covers {coverage:.0%} of the quote")
        lines.append(f"  quote: {quote.full_quote}")
        lines.append("")
    for old, reason in out.dropped:
        lines.append(f"DROPPED  old {_anchor(old)}  speaker={old['speaker']!r}")
        lines.append(f"  excerpt: {old['excerpt']}")
        lines.append(f"  reason: {reason}")
        lines.append("")
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Re-anchor speaker gold onto a new draft.")
    parser.add_argument("--gold", type=Path, required=True, help="old gold YAML")
    parser.add_argument("--script", type=Path, required=True, help="new draft script.json")
    parser.add_argument("--out", type=Path, required=True, help="new gold YAML to write")
    parser.add_argument("--report", type=Path, required=True, help="report for unmatched entries")
    parser.add_argument(
        "--resolutions", type=Path, default=None, help="optional YAML list of decisions"
    )
    args = parser.parse_args(argv)
    try:
        header, entries, machines = load_gold(args.gold)
        quotes = contexts_from_script(args.script, book="")
        resolutions = load_resolutions(args.resolutions) if args.resolutions else []
        out = reanchor(entries, machines, quotes, resolutions)
    except (ValueError, OSError) as exc:
        print(f"reanchor failed: {exc}", file=sys.stderr)
        return 1

    text = render_gold(header, [(new, machine) for _, new, machine in out.kept])
    written = yaml.safe_load(text) or []
    problems = check_speakers(entries, written)
    if written != [new for _, new, _ in out.kept]:
        problems.append("written file does not round-trip to the kept entries")
    if problems:
        for problem in problems:
            print(f"speaker check failed: {problem}", file=sys.stderr)
        return 1

    collided = sum(len(group) for group in out.collisions)
    counts = (
        f"kept: {len(out.kept)}, no match: {len(out.missing)}, multiple: {len(out.multiple)}, "
        f"collision: {collided}, dropped: {len(out.dropped)}, review: {len(out.review)}"
    )
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_bytes(text.encode("utf-8"))
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(
        format_report(args.gold, args.script, len(quotes), counts, out),
        encoding="utf-8",
    )
    print(f"script quotes: {len(quotes)}")
    print(counts)
    print(f"wrote {args.out} and {args.report}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
