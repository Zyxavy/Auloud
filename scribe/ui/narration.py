"""Book-local settings, selection counts and bounded passage previews."""

import json
from pathlib import Path

from audio.narration import Narration
from build import CACHE_DIRNAME, _resolve_selection
from bundle.models import ChapterFile
from lock import acquire_work_lock
from . import cast, scene


class Conflict(ValueError):
    pass


def save(work: Path, tuning: Narration, revision: str) -> None:
    with acquire_work_lock(work, cmd="save narration"):
        if Narration.load(work).revision() != revision:
            raise Conflict("Narration changed. Reopen the settings before saving.")
        temp = work / "narration.tmp"
        temp.write_text(json.dumps(tuning.payload(), ensure_ascii=False, indent=2), encoding="utf8")
        temp.replace(work / "narration.json")


def selection(work: Path, data: dict):
    for field in ("chapters", "pages"):
        if data.get(field) is not None and not isinstance(data[field], str):
            raise ValueError("Use a chapter or page range")
    raw = json.loads((work / "script.json").read_bytes())
    chapters = [ChapterFile.from_dict(row) for row in raw["chapters"]]
    selected, _ = _resolve_selection(
        chapters, chapters_spec=data.get("chapters"), pages_spec=data.get("pages")
    )
    if not selected:
        raise ValueError("Select at least one chapter")
    return chapters, selected


def matches(work, tuning, data):
    chapters, selected = selection(work, data)
    inside = set(selected)
    counts = [dict(inside=0, outside=0, other_chapters=[]) for _ in tuning.rules]
    for chapter in chapters:
        hits = [0] * len(counts)
        for sentence in chapter.sentences_in_order():
            tuning.spoken(sentence.text, hits)
        for row, count in zip(counts, hits):
            if chapter.chapter in inside:
                row["inside"] += count
            elif count:
                row["outside"] += count
                row["other_chapters"].append(chapter.chapter)
    return dict(first_chapter=selected[0], counts=counts)


def preview(root, work, tuning, data):
    chapters, selected = selection(work, data)
    index = data.get("chapter", selected[0])
    sid = data.get("sid", 1)
    count = data.get("count", 4)
    if type(index) is not int or index not in selected:
        raise ValueError("Choose a chapter in the selected range")
    chapter = chapters[index - 1]
    sentences = chapter.sentences_in_order()
    if type(sid) is not int or not 1 <= sid <= len(sentences):
        raise ValueError("Choose a starting sentence in this chapter")
    if type(count) is not int or not 1 <= count <= scene.MAX_SCENE_SENTENCES:
        raise ValueError("Choose between one and eight sentences")
    excerpt = sentences[sid - 1 : sid - 1 + count]
    if sum(max(len(s.text), len(tuning.spoken(s.text))) for s in excerpt) > scene.MAX_SCENE_CHARS:
        raise ValueError("Choose a shorter passage (up to 1200 spoken characters)")
    voices, _, _ = cast.read_cast_state(work)
    clip = scene.passage(chapter, voices, excerpt, sid)
    return scene.render_wav(clip, cast.resolve_models_dir(root), work / CACHE_DIRNAME, tuning)
