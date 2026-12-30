"""Book-local settings, selection counts and bounded passage previews."""

from book_narration import Conflict as Conflict, matches as matches, save as save, selection
from build import CACHE_DIRNAME
from . import cast, scene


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
