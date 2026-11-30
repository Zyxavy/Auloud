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

"""CA5: blind review packets for the speaker gold (dev-only).

Synthetic draft scripts only, no book text. Checks: packets never show a
prediction field, every quote lands in exactly one packet, packets hold 50
quotes, ids round-trip through parse_id to gold anchors, and the [[ ]] marker
wraps only the quote it belongs to.
"""

from __future__ import annotations

import itertools
import json
import re
from collections import Counter
from pathlib import Path

import yaml

from dev import make_review_packet as mrp
from dev.eval_speakers import load_gold_entries
from dev.real_contexts import contexts_from_script

GOLD_DIR = Path(__file__).resolve().parents[2] / "spec" / "fixtures" / "speakers-gold"

SENTINEL_SPEAKER = "ZZ-PREDICTED-SPEAKER"
SENTINEL_RULE = "ZZ-PREDICTED-RULE"
SENTINEL_CONFIDENCE = "ZZ-PREDICTED-CONFIDENCE"
REVIEW_TEXT = "Test review instructions.\n"
ID_HEADER = re.compile(r"^### (ch\d+-b\d+-q\d+)$", re.MULTILINE)
_SIDS = itertools.count(1)

CAST = {
    "aliases": {"Mr. Darcy": ["Darcy"]},
    "characters": {
        "Elizabeth": {"speed": 1.0, "voice": "bf_isabella"},
        "Mr. Darcy": {"speed": 1.0, "voice": "jf_alpha"},
    },
    "default_female": {"speed": 1.0, "voice": "af_bella"},
    "default_male": {"speed": 1.0, "voice": "am_adam"},
    "first_person": "narrator",
    "narrator": {"engine": "kokoro", "speed": 1.0, "voice": "am_onyx"},
}


def _sentence(text: str, quote: tuple[int, int, int] | None) -> dict:
    """One script.json sentence; dialogue carries sentinel prediction fields."""
    base = {"sid": next(_SIDS), "text": text, "split_pair": None, "start_ms": 0, "end_ms": 0}
    if quote is None:
        return {
            **base,
            "kind": "narration",
            "speaker": "narrator",
            "confidence": "high",
            "quote": None,
        }
    chapter, block, number = quote
    return {
        **base,
        "kind": "dialogue",
        "speaker": SENTINEL_SPEAKER,
        "confidence": SENTINEL_CONFIDENCE,
        "quote": {"chapter": chapter, "block": block, "quote": number, "rule": SENTINEL_RULE},
    }


def _block(chapter: int, block_id: int, parts: list) -> dict:
    """parts: plain str = narration; (str, quote_no) = dialogue quote."""
    sentences = []
    for part in parts:
        if isinstance(part, tuple):
            text, number = part
            sentences.append(_sentence(text, (chapter, block_id, number)))
        else:
            sentences.append(_sentence(part, None))
    text = "".join(s["text"] for s in sentences)
    return {"id": block_id, "type": "para", "text": text, "sentences": sentences}


def _one_quote_chapter(chapter: int, count: int) -> dict:
    """A chapter of `count` blocks, each holding one quote."""
    blocks = [_block(chapter, b, [(f'"Line {chapter}.{b}."', 1)]) for b in range(1, count + 1)]
    return {"chapter": chapter, "title": f"Chapter {chapter}", "blocks": blocks}


def _write_inputs(tmp_path: Path, chapters: list[dict]) -> tuple[Path, Path]:
    tmp_path.mkdir(parents=True, exist_ok=True)
    script = tmp_path / "script.json"
    script.write_text(
        json.dumps({"book_id": "pride-and-prejudice", "chapters": chapters}), encoding="utf-8"
    )
    cast = tmp_path / "cast.yaml"
    cast.write_text(yaml.safe_dump(CAST, sort_keys=True), encoding="utf-8")
    return script, cast


def _packets(
    tmp_path: Path, chapters: list[dict], *, per_packet: int = 50, min_quotes: int = 1
) -> list[str]:
    script, cast = _write_inputs(tmp_path, chapters)
    return mrp.build_packets(
        script,
        cast,
        book="pride-and-prejudice",
        per_packet=per_packet,
        min_quotes=min_quotes,
        review_text=REVIEW_TEXT,
    )


def _section(packet: str, qid: str) -> str:
    """The text of one quote's section, from its header to the next header."""
    start = packet.index(f"### {qid}\n")
    rest = packet[start + 1 :]
    end = rest.find("\n### ")
    return packet[start:] if end < 0 else packet[start : start + 1 + end]


def test_parse_id_round_trips_gold_anchors():
    entries, _ = load_gold_entries(GOLD_DIR)
    assert entries
    for entry in entries:
        _book, chapter, block, quote = entry.key
        qid = mrp.make_id(chapter, block, quote)
        assert mrp.parse_id(qid) == (chapter, block, quote)
    assert mrp.parse_id("ch1-b8-q1") == (1, 8, 1)


def test_parse_id_rejects_malformed_ids():
    for bad in ("ch1-b8", "p1-b8-q1", "ch1-b8-q1x", ""):
        try:
            mrp.parse_id(bad)
        except ValueError:
            continue
        raise AssertionError(f"parse_id accepted {bad!r}")


def test_packets_hide_every_prediction_field(tmp_path):
    packets = _packets(tmp_path, [_one_quote_chapter(1, 3)])
    assert len(packets) == 1
    text = packets[0]
    for sentinel in (SENTINEL_SPEAKER, SENTINEL_RULE, SENTINEL_CONFIDENCE):
        assert sentinel not in text
    assert '"rule"' not in text and "confidence:" not in text and "speaker:" not in text


def test_names_header_lists_cast_names_without_generic_voices(tmp_path):
    packet = _packets(tmp_path, [_one_quote_chapter(1, 1)])[0]
    names = packet.split("## Character names", 1)[1].split("## Review instructions", 1)[0]
    for name in ("Elizabeth", "Mr. Darcy", "Darcy"):
        assert f"- {name}" in names
    for generic in ("narrator", "default_female", "default_male"):
        assert generic not in names


def test_every_quote_appears_once_in_fifty_per_packet_files(tmp_path):
    chapters = [_one_quote_chapter(1, 60), _one_quote_chapter(2, 60), _one_quote_chapter(3, 5)]
    packets = _packets(tmp_path, chapters, per_packet=50, min_quotes=100)
    counts = [len(ID_HEADER.findall(p)) for p in packets]
    assert counts == [50, 50, 20]
    seen = Counter(qid for p in packets for qid in ID_HEADER.findall(p))
    expected = {mrp.make_id(c, b, 1) for c in (1, 2) for b in range(1, 61)}
    assert set(seen) == expected
    assert all(n == 1 for n in seen.values())


def test_selection_takes_whole_chapters_until_min_quotes(tmp_path):
    chapters = [_one_quote_chapter(1, 30), _one_quote_chapter(2, 30), _one_quote_chapter(3, 30)]
    packets = _packets(tmp_path, chapters, min_quotes=50)
    chapters_in_packets = {
        int(qid.split("-")[0][2:]) for p in packets for qid in ID_HEADER.findall(p)
    }
    assert chapters_in_packets == {1, 2}


def test_marker_wraps_only_the_quote_it_belongs_to(tmp_path):
    block = _block(1, 4, [('"Yes, dear."', 1), " Then she laughed. ", ('"No, never."', 2)])
    packet = _packets(tmp_path, [{"chapter": 1, "title": "One", "blocks": [block]}], min_quotes=1)[
        0
    ]
    first = _section(packet, "ch1-b4-q1")
    second = _section(packet, "ch1-b4-q2")
    assert '[["Yes, dear."]]' in first and '[["No, never."]]' not in first
    assert '[["No, never."]]' in second and '[["Yes, dear."]]' not in second


def test_two_paragraphs_before_and_after_within_the_chapter(tmp_path):
    blocks = [
        _block(1, 1, ["Alpha text."]),
        _block(1, 2, ["Bravo text."]),
        _block(1, 3, [('"Charlie."', 1)]),
        _block(1, 4, ["Delta text."]),
        _block(1, 5, ["Echo text."]),
        _block(1, 6, ["Foxtrot text."]),
    ]
    packet = _packets(tmp_path, [{"chapter": 1, "title": "One", "blocks": blocks}])[0]
    section = _section(packet, "ch1-b3-q1")
    for text in ("Alpha text.", "Bravo text.", "Delta text.", "Echo text."):
        assert text in section
    assert "Foxtrot text." not in section
    assert '[["Charlie."]]' in section


def test_main_writes_numbered_packet_files(tmp_path):
    script, cast = _write_inputs(
        tmp_path / "in", [_one_quote_chapter(1, 60), _one_quote_chapter(2, 60)]
    )
    out_dir = tmp_path / "out"
    code = mrp.main(
        [
            "--script",
            str(script),
            "--cast",
            str(cast),
            "--book",
            "pride-and-prejudice",
            "--out-dir",
            str(out_dir),
            "--per-packet",
            "50",
            "--min-quotes",
            "100",
        ]
    )
    assert code == 0
    files = sorted(p.name for p in out_dir.glob("packet-*.md"))
    assert files == ["packet-01.md", "packet-02.md", "packet-03.md"]
    first_line = mrp.REVIEW_PATH.read_text(encoding="utf-8").strip().splitlines()[0]
    assert first_line in (out_dir / "packet-01.md").read_text(encoding="utf-8")


def test_rerun_with_fewer_quotes_leaves_no_stale_packet(tmp_path):
    script, cast = _write_inputs(
        tmp_path / "in", [_one_quote_chapter(1, 60), _one_quote_chapter(2, 60)]
    )
    out_dir = tmp_path / "out"
    base = [
        "--script",
        str(script),
        "--cast",
        str(cast),
        "--book",
        "pride-and-prejudice",
        "--out-dir",
        str(out_dir),
        "--per-packet",
        "50",
    ]
    assert mrp.main([*base, "--min-quotes", "100"]) == 0
    assert mrp.main([*base, "--min-quotes", "50"]) == 0
    assert sorted(p.name for p in out_dir.glob("packet-*.md")) == ["packet-01.md", "packet-02.md"]


def test_cast_names_drops_possessive_surfaces():
    cast = {
        "characters": {"Elizabeth": {}},
        "aliases": {"Mr. Darcy": ["Darcy", "Darcy's", "Mr. Darcy" + chr(0x2019) + "s"]},
    }
    assert mrp.cast_names(cast) == ["Darcy", "Elizabeth", "Mr. Darcy"]


def test_packet_ids_match_the_selected_chapters_of_the_enumeration(tmp_path):
    chapters = [_one_quote_chapter(1, 30), _one_quote_chapter(2, 30), _one_quote_chapter(3, 30)]
    script, cast = _write_inputs(tmp_path, chapters)
    packets = mrp.build_packets(
        script, cast, book="pride-and-prejudice", per_packet=50, min_quotes=50
    )
    got = {qid for packet in packets for qid in ID_HEADER.findall(packet)}
    contexts = contexts_from_script(script, book="pride-and-prejudice")
    expected = {mrp.make_id(c.chapter, c.block, c.quote) for c in contexts if c.chapter in {1, 2}}
    assert len(expected) == 60
    assert got == expected
