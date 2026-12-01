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

"""Blind review packets for the speaker gold (V4 Casting CA5, dev-only).

Writes `packet-NN.md` files that a reviewer LLM labels without seeing any
rule prediction. Quotes come from :func:`dev.real_contexts.contexts_from_script`
(the same enumeration as `dev/make_gold_prelabels.py`), taken in chapter
order: whole chapters from the first chapter with dialogue, until at least
`min_quotes` quotes are covered.

Each packet has a header (book, character names from `cast.yaml` keys and
aliases with generic voices left out, the REVIEW.md instructions in full), then
one section per quote: id `ch<chapter>-b<block>-q<quote>`, the two paragraphs
before, the quote's own paragraph with that quote wrapped in `[[ ]]`, and the
two paragraphs after. Paragraphs are blocks in chapter order; empty blocks
(scene breaks) are skipped. Context never crosses a chapter.

No prediction field (speaker, surface, rule, confidence, attribution) is read
or written. Dev-only: the library never imports this module.

Run from `scribe/`::

    uv run python -m dev.make_review_packet --script <script.json> --cast <cast.yaml> \\
        --book <book-id> --out-dir <dir> [--per-packet 50] [--min-quotes 150]
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from collections.abc import Mapping
from pathlib import Path

# Dev script: make the scribe/ tree importable so `text.*`/`dev.*` resolve
# when run as `uv run python -m dev.make_review_packet`.
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from dev.real_contexts import contexts_from_script  # noqa: E402
from text.cast import read_cast  # noqa: E402
from text.speakers import QuoteContext  # noqa: E402

#: The reviewer instructions pasted into every packet.
REVIEW_PATH = (
    Path(__file__).resolve().parents[2] / "spec" / "fixtures" / "speakers-gold" / "REVIEW.md"
)

#: Voices that are not characters; kept out of the name list.
GENERIC_VOICES = frozenset({"narrator", "default_female", "default_male"})

#: Paragraphs shown before and after the quote's own paragraph.
CONTEXT_BLOCKS = 2

_ID = re.compile(r"ch(\d+)-b(\d+)-q(\d+)")
_HEADER = re.compile(r"^### (ch\d+-b\d+-q\d+)$", re.MULTILINE)


def make_id(chapter: int, block: int, quote: int) -> str:
    """Review id for a gold anchor: ``ch<chapter>-b<block>-q<quote>``."""
    return f"ch{chapter}-b{block}-q{quote}"


def parse_id(qid: str) -> tuple[int, int, int]:
    """Inverse of :func:`make_id`: the ``(chapter, block, quote)`` anchor.

    Raises :class:`ValueError` for anything that is not a review id.
    """
    match = _ID.fullmatch(qid.strip())
    if match is None:
        raise ValueError(f"not a review id: {qid!r}")
    chapter, block, quote = (int(part) for part in match.groups())
    return chapter, block, quote


def cast_names(cast: dict) -> list[str]:
    """Character keys and alias surfaces from `cast.yaml`, generic voices and possessives out."""
    characters = cast.get("characters") or {}
    aliases = cast.get("aliases") or {}
    possessives = ("'s", "’s")
    names: set[object] = set(characters)
    for owner, surfaces in aliases.items():
        names.add(owner)
        if isinstance(surfaces, list):
            names.update(surfaces)
        else:
            names.add(surfaces)
    kept = {
        n
        for n in names
        if isinstance(n, str)
        and n.strip()
        and n not in GENERIC_VOICES
        and not n.endswith(possessives)
    }
    return sorted(kept, key=str.casefold)


def _paragraphs(script_path: Path | str) -> dict[int, list[tuple[int, str]]]:
    """Per chapter number, the ``(block id, text)`` paragraphs in order.

    A paragraph is a block's sentence texts joined in file order (the same
    join :mod:`dev.real_contexts` uses). Blocks with no text are skipped.
    """
    raw = json.loads(Path(script_path).read_text(encoding="utf-8"))
    paragraphs: dict[int, list[tuple[int, str]]] = {}
    for chapter_file in raw["chapters"]:
        number = chapter_file.get("chapter")
        if not isinstance(number, int):
            continue
        blocks: list[tuple[int, str]] = []
        for block in chapter_file.get("blocks") or []:
            text = "".join(s.get("text", "") for s in block.get("sentences") or [])
            if text.strip():
                blocks.append((block["id"], text))
        paragraphs[number] = blocks
    return paragraphs


def select_quotes(contexts: list[QuoteContext], min_quotes: int) -> list[QuoteContext]:
    """Whole chapters in order, until at least `min_quotes` quotes are covered.

    Raises :class:`ValueError` when the book holds fewer quotes than asked for.
    """
    chosen: list[int] = []
    covered = 0
    for chapter in sorted({c.chapter for c in contexts}):
        if covered >= min_quotes:
            break
        chosen.append(chapter)
        covered += sum(1 for c in contexts if c.chapter == chapter)
    if covered < min_quotes:
        raise ValueError(
            f"book has {covered} dialogue quotes, fewer than --min-quotes {min_quotes}"
        )
    keep = set(chosen)
    picked = [c for c in contexts if c.chapter in keep]
    return sorted(picked, key=lambda c: (c.chapter, c.block, c.quote))


def _marked_paragraphs(contexts: list[QuoteContext]) -> dict[tuple[int, int, int], str]:
    """Each quote's paragraph with only that quote wrapped in ``[[ ]]``.

    Quotes are searched in quote-number order inside their shared paragraph,
    so two identical quotes in one paragraph each get their own position.
    """
    by_block: dict[tuple[int, int], list[QuoteContext]] = {}
    for ctx in contexts:
        by_block.setdefault((ctx.chapter, ctx.block), []).append(ctx)
    marked: dict[tuple[int, int, int], str] = {}
    for members in by_block.values():
        text = members[0].block_text
        cursor = 0
        for ctx in sorted(members, key=lambda c: c.quote):
            start = text.find(ctx.full_quote, cursor)
            if start < 0:
                raise ValueError(
                    f"{make_id(ctx.chapter, ctx.block, ctx.quote)}: quote text not in its paragraph"
                )
            end = start + len(ctx.full_quote)
            marked[(ctx.chapter, ctx.block, ctx.quote)] = (
                text[:start] + "[[" + text[start:end] + "]]" + text[end:]
            )
            cursor = end
    return marked


def _quote_section(
    ctx: QuoteContext,
    marked_text: str,
    paragraphs: list[tuple[int, str]],
    notes: tuple[str, ...] = (),
) -> str:
    """One quote's section: id, optional notes, two paragraphs before, the quote, two after."""
    index = next((i for i, (block_id, _) in enumerate(paragraphs) if block_id == ctx.block), None)
    if index is None:
        raise ValueError(
            f"{make_id(ctx.chapter, ctx.block, ctx.quote)}: paragraph not found in chapter"
        )
    before = [text for _, text in paragraphs[max(0, index - CONTEXT_BLOCKS) : index]]
    after = [text for _, text in paragraphs[index + 1 : index + 1 + CONTEXT_BLOCKS]]
    lines = [f"### {make_id(ctx.chapter, ctx.block, ctx.quote)}", ""]
    if notes:
        lines += [*notes, ""]
    for text in [*before, marked_text, *after]:
        lines += [text, ""]
    return "\n".join(lines)


def quote_sections(
    script_path: Path | str,
    contexts: list[QuoteContext],
    quotes: list[QuoteContext],
    notes: Mapping[tuple[int, int, int], tuple[str, ...]] | None = None,
) -> list[str]:
    """Rendered sections for `quotes`, in reading order.

    `contexts` is every quote of the book: each paragraph marks all of its quotes, so a
    section chosen alone still shows its neighbours' brackets. `notes` adds lines under a
    quote's id (the second look uses them for its candidate answers).
    """
    marked = _marked_paragraphs(contexts)
    paragraphs = _paragraphs(script_path)
    sections = []
    for ctx in sorted(quotes, key=lambda c: (c.chapter, c.block, c.quote)):
        chapter_paragraphs = paragraphs.get(ctx.chapter)
        if chapter_paragraphs is None:
            raise ValueError(f"chapter {ctx.chapter} has no paragraphs in the script")
        anchor = (ctx.chapter, ctx.block, ctx.quote)
        sections.append(
            _quote_section(ctx, marked[anchor], chapter_paragraphs, (notes or {}).get(anchor, ()))
        )
    return sections


def render_packet(title: str, book: str, names: list[str], review: str, sections: list[str]) -> str:
    """One packet file: title, character names, the review text in full, then the quotes."""
    lines = [
        f"# {title}",
        "",
        f"Book: {book}",
        f"Quotes in this packet: {len(sections)}",
        "",
        "## Character names",
        "",
    ]
    lines += [f"- {name}" for name in names] if names else ["(none)"]
    lines += ["", "## Review instructions", "", review.strip(), "", "## Quotes", ""]
    return "\n".join(lines) + "\n" + "\n".join(sections)


def build_packets(
    script_path: Path | str,
    cast_path: Path | str,
    *,
    book: str,
    per_packet: int = 50,
    min_quotes: int = 150,
    review_text: str | None = None,
) -> list[str]:
    """Render the packet texts (not yet written), 50 quotes each by default.

    `review_text` defaults to the full REVIEW.md file.
    """
    if per_packet < 1:
        raise ValueError(f"per_packet must be at least 1 (got {per_packet})")
    if min_quotes < 0:
        raise ValueError(f"min_quotes must not be negative (got {min_quotes})")
    review = REVIEW_PATH.read_text(encoding="utf-8") if review_text is None else review_text
    names = cast_names(read_cast(cast_path))
    contexts = contexts_from_script(script_path, book=book)
    chosen = select_quotes(contexts, min_quotes)
    sections = quote_sections(script_path, contexts, chosen)
    chunks = [sections[i : i + per_packet] for i in range(0, len(sections), per_packet)]
    return [
        render_packet(
            f"Blind review packet {number:02d} of {len(chunks):02d}",
            book,
            names,
            review,
            chunk,
        )
        for number, chunk in enumerate(chunks, start=1)
    ]


def write_packets(out_dir: Path | str, packets: list[str]) -> list[Path]:
    """Write `packet-01.md`, `packet-02.md`, ... into `out_dir`.

    Old `packet-*.md` files there are removed first, so a rerun with fewer
    quotes leaves no stale packet behind.
    """
    directory = Path(out_dir)
    directory.mkdir(parents=True, exist_ok=True)
    for stale in directory.glob("packet-*.md"):
        stale.unlink()
    paths = []
    for number, text in enumerate(packets, start=1):
        path = directory / f"packet-{number:02d}.md"
        path.write_text(text, encoding="utf-8")
        paths.append(path)
    return paths


def main(argv: list[str] | None = None) -> int:
    """Parse args, write the packets, print what was written."""
    parser = argparse.ArgumentParser(description="Write blind review packets for the speaker gold.")
    parser.add_argument("--script", type=Path, required=True, help="draft script.json")
    parser.add_argument("--cast", type=Path, required=True, help="cast.yaml (names only are read)")
    parser.add_argument("--book", required=True, help="book id for quote keys")
    parser.add_argument("--out-dir", type=Path, required=True, help="directory for packet-NN.md")
    parser.add_argument("--per-packet", type=int, default=50, help="quotes per packet (default 50)")
    parser.add_argument(
        "--min-quotes", type=int, default=150, help="cover whole chapters to this many quotes"
    )
    args = parser.parse_args(argv)
    try:
        packets = build_packets(
            args.script,
            args.cast,
            book=args.book,
            per_packet=args.per_packet,
            min_quotes=args.min_quotes,
        )
        paths = write_packets(args.out_dir, packets)
    except (ValueError, OSError, KeyError) as exc:
        print(f"review packets failed: {exc}", file=sys.stderr)
        return 1
    ids = [qid for text in packets for qid in _HEADER.findall(text)]
    chapters = sorted({parse_id(qid)[0] for qid in ids})
    print(f"wrote {len(paths)} packet(s) to {args.out_dir}: " + ", ".join(p.name for p in paths))
    span = f"{chapters[0]}-{chapters[-1]}" if chapters else "none"
    print(f"quotes: {len(ids)}, chapters: {span}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
