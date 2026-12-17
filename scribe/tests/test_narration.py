"""Behavior tests for book-local narration profiles and pronunciation rules."""

from __future__ import annotations

import json
import shutil
from pathlib import Path

import numpy as np
import pytest
from ebooklib import epub

from audio.assemble import assemble_chapter
from audio.narration import Narration
from build import run_build
from bundle.models import Block, ChapterFile, Sentence
from draft import book_id_for_file
from tts.base import TTSEngine


class FakeEngine(TTSEngine):
    def __init__(self) -> None:
        self.calls: list[tuple[str, str, float]] = []

    @property
    def sample_rate(self) -> int:
        return 24_000

    @property
    def engine_version(self) -> str:
        return "narration-test"

    def synth(self, text: str, voice: str, speed: float) -> np.ndarray:
        self.calls.append((text, voice, float(speed)))
        return np.full(2400, 0.25, dtype=np.float32)


def _book(path: Path, title: str = "Narration Test") -> Path:
    book = epub.EpubBook()
    book.set_identifier(f"narration-{title}")
    book.set_title(title)
    book.set_language("en")
    book.add_author("Test Author")
    body = " ".join(["The old house was quiet. She said hello to Dr. Smith."] * 30)
    item = epub.EpubHtml(title="Chapter One", file_name="chapter.xhtml", lang="en")
    item.content = f"<h1>Chapter One</h1><p>{body}</p>"
    book.add_item(item)
    book.toc = [epub.Link("chapter.xhtml", "Chapter One", "chapter")]
    book.add_item(epub.EpubNcx())
    book.add_item(epub.EpubNav())
    book.spine = ["nav", item]
    epub.write_epub(str(path), book)
    return path


def _narration_file(source: Path, work_root: Path, data: dict) -> Path:
    book_id, _ = book_id_for_file(source)
    folder = work_root / book_id
    folder.mkdir(parents=True, exist_ok=True)
    target = folder / "narration.json"
    target.write_text(json.dumps(data), encoding="utf-8")
    return target


def _chapter(blocks: list[Block]) -> ChapterFile:
    return ChapterFile(spec_version="1.0", chapter=1, title="Test", duration_ms=0, blocks=blocks)


def _sentence(sid: int, text: str, **kwargs: object) -> Sentence:
    return Sentence(sid=sid, speaker="narrator", text=text, **kwargs)


def _synth(_sentence: Sentence) -> np.ndarray:
    return np.full(24_000, 0.25, dtype=np.float32)


@pytest.mark.parametrize("profile", ["default", "natural", "dramatic", "fast"])
def test_narration_profile_selects_pacing(profile: str) -> None:
    chapter = _chapter(
        [
            Block(id=1, type="para", sentences=[_sentence(1, "First."), _sentence(2, "Second.")]),
        ]
    )
    default = assemble_chapter(chapter, _synth, profile="default")
    selected = assemble_chapter(chapter, _synth, profile=profile)
    assert len(selected.pcm) > 0
    assert [(t.sid, t.end_ms - t.start_ms) for t in selected.timings] == [
        (t.sid, t.end_ms - t.start_ms) for t in default.timings
    ]
    if profile == "default":
        assert selected.duration_ms == default.duration_ms
    else:
        assert selected.duration_ms != default.duration_ms


def test_profiles_shape_scene_break_dialogue_and_interruption_pauses() -> None:
    chapter = _chapter(
        [
            Block(
                id=2,
                type="para",
                sentences=[
                    _sentence(1, "Narration."),
                    _sentence(2, "‘Wait!’", kind="dialogue"),
                ],
            ),
            Block(
                id=3,
                type="para",
                sentences=[
                    _sentence(3, "But\u2014"),
                    _sentence(4, "she stopped."),
                    _sentence(5, "‘Go!’", kind="dialogue", split_pair=7),
                    _sentence(6, "he shouted.", split_pair=7),
                ],
            ),
            Block(id=4, type="break"),
            Block(id=5, type="para", sentences=[_sentence(7, "Later.")]),
        ]
    )
    out = assemble_chapter(chapter, _synth, profile="dramatic")
    gaps = [b.start_ms - a.end_ms for a, b in zip(out.timings, out.timings[1:])]
    assert len(gaps) == 6
    assert gaps[0] == 350  # regular sentence pause before dialogue
    assert gaps[1] == 530  # dialogue turn pause
    assert gaps[2] == 140  # interruption pause on the dash
    assert gaps[4] == 150  # paired dialogue/tag boundary
    assert gaps[5] > gaps[0]  # explicit scene break separates the later line


def test_narration_parse_spoken_longest_casefold_and_single_pass() -> None:
    narration = Narration.parse(
        {
            "profile": "natural",
            "rules": [
                {"match": "St. John", "say": "Saint John"},
                {"match": "St.", "say": "Street"},
                {"match": "NASA", "say": "N A S A"},
            ],
        }
    )
    assert narration.spoken("st. JOHN met NASA and St. elsewhere") == (
        "Saint John met N A S A and Street elsewhere"
    )
    assert narration.spoken("NASA, Nasally NASAs NASA_1 (nasa)!") == (
        "N A S A, Nasally NASAs NASA_1 (N A S A)!"
    )
    chained = Narration.parse(
        {
            "profile": "default",
            "rules": [
                {"match": "A", "say": "B"},
                {"match": "B", "say": "C"},
            ],
        }
    )
    assert chained.spoken("A B") == "B C"


@pytest.mark.parametrize(
    "rules",
    [
        [{"match": "word", "say": "same"}, {"match": "WORD", "say": "again"}],
        [{"match": "", "say": "empty"}],
        [{"match": "word", "say": "<break time='1s'/>"}],
        [{"match": "word", "say": "[phoneme]"}],
        [{"match": "word", "say": "<speak>word</speak>"}],
    ],
)
def test_narration_parse_rejects_duplicate_invalid_or_markup(rules: list[dict]) -> None:
    with pytest.raises(ValueError):
        Narration.parse({"profile": "default", "rules": rules})


@pytest.mark.parametrize("profile", ["default", "natural", "dramatic", "fast"])
def test_narration_parse_accepts_supported_profiles(profile: str) -> None:
    assert Narration.parse({"profile": profile, "rules": []}).profile == profile


def test_run_build_pause_only_change_reuses_speech(tmp_path: Path) -> None:
    if shutil.which("ffmpeg") is None or shutil.which("ffprobe") is None:
        pytest.skip("ffmpeg/ffprobe not on PATH")
    source = _book(tmp_path / "book.epub")
    work, out = tmp_path / "work", tmp_path / "bundle"
    narration = _narration_file(source, work, {"profile": "default", "rules": []})
    first_engine = FakeEngine()
    first = run_build(source, work_root=work, out_dir=out, engine=first_engine, show_progress=False)
    assert first.rendered == 1 and first_engine.calls
    book_id, _ = book_id_for_file(source)
    first_text = json.loads(
        (work / book_id / "render" / "text" / "ch001.json").read_text(encoding="utf-8")
    )
    first_sentences = [s for b in first_text["blocks"] for s in b.get("sentences", [])]
    first_duration = first_text["duration_ms"]
    first_signature = [
        (s["sid"], s["text"], s.get("spans", []), s["start_ms"], s["end_ms"])
        for s in first_sentences
    ]
    assert first_duration > 0
    assert first_signature
    narration.write_text(json.dumps({"profile": "dramatic", "rules": []}), encoding="utf-8")
    second_engine = FakeEngine()
    second = run_build(
        source, work_root=work, out_dir=out, engine=second_engine, show_progress=False
    )
    assert second.rendered == 1
    assert second_engine.calls == []
    second_engine = FakeEngine()
    second = run_build(
        source, work_root=work, out_dir=out, engine=second_engine, show_progress=False
    )
    assert second.rendered == 0 and second.skipped == 1
    assert second_engine.calls == []
    second_text = json.loads(
        (work / book_id / "render" / "text" / "ch001.json").read_text(encoding="utf-8")
    )
    second_sentences = [s for b in second_text["blocks"] for s in b.get("sentences", [])]
    second_signature = [
        (s["sid"], s["text"], s.get("spans", []), s["start_ms"], s["end_ms"])
        for s in second_sentences
    ]
    assert [
        (sid, text, spans, end - start) for sid, text, spans, start, end in second_signature
    ] == [(sid, text, spans, end - start) for sid, text, spans, start, end in first_signature]
    assert [start for _, _, _, start, _ in second_signature] != [
        start for _, _, _, start, _ in first_signature
    ]
    assert [end for _, _, _, _, end in second_signature] != [
        end for _, _, _, _, end in first_signature
    ]
    assert second_text["duration_ms"] != first_duration


def test_run_build_pronunciation_rules_are_selective_and_undoable(tmp_path: Path) -> None:
    if shutil.which("ffmpeg") is None or shutil.which("ffprobe") is None:
        pytest.skip("ffmpeg/ffprobe not on PATH")
    source = _book(tmp_path / "book.epub")
    work, out = tmp_path / "work", tmp_path / "bundle"
    narration = _narration_file(source, work, {"profile": "default", "rules": []})
    first_engine = FakeEngine()
    run_build(source, work_root=work, out_dir=out, engine=first_engine, show_progress=False)
    original = {call[0] for call in first_engine.calls}

    narration.write_text(
        json.dumps(
            {
                "profile": "default",
                "rules": [
                    {"match": "Dr. Smith", "say": "Doctor Smith"},
                ],
            }
        ),
        encoding="utf-8",
    )
    changed_engine = FakeEngine()
    changed = run_build(
        source, work_root=work, out_dir=out, engine=changed_engine, show_progress=False
    )
    assert changed.rendered == 1
    assert changed_engine.calls
    assert {text.strip() for text, _, _ in changed_engine.calls} == {
        "She said hello to Doctor Smith."
    }
    assert all(text not in original for text, _, _ in changed_engine.calls)

    narration.write_text(json.dumps({"profile": "default", "rules": []}), encoding="utf-8")
    undo_engine = FakeEngine()
    undo = run_build(source, work_root=work, out_dir=out, engine=undo_engine, show_progress=False)
    assert undo.rendered == 1
    assert undo_engine.calls == []  # the original pronunciation cache entries are reusable


def test_narration_files_are_isolated_by_book(tmp_path: Path) -> None:
    if shutil.which("ffmpeg") is None or shutil.which("ffprobe") is None:
        pytest.skip("ffmpeg/ffprobe not on PATH")
    first, second = (
        _book(tmp_path / "one.epub", "Book One"),
        _book(tmp_path / "two.epub", "Book Two"),
    )
    work = tmp_path / "work"
    first_config = _narration_file(first, work, {"profile": "fast", "rules": []})
    _narration_file(second, work, {"profile": "dramatic", "rules": []})
    assert first_config.parent != (work / book_id_for_file(second)[0])
    assert json.loads(first_config.read_text(encoding="utf-8"))["profile"] == "fast"
    first_result = run_build(
        first, work_root=work, out_dir=tmp_path / "one", engine=FakeEngine(), show_progress=False
    )
    second_result = run_build(
        second, work_root=work, out_dir=tmp_path / "two", engine=FakeEngine(), show_progress=False
    )
    assert first_result.rendered == second_result.rendered == 1
    first_id, _ = book_id_for_file(first)
    second_id, _ = book_id_for_file(second)
    first_render = json.loads(
        (work / first_id / "render" / "text" / "ch001.json").read_text(encoding="utf-8")
    )
    second_render = json.loads(
        (work / second_id / "render" / "text" / "ch001.json").read_text(encoding="utf-8")
    )
    assert first_render["duration_ms"] != second_render["duration_ms"]
