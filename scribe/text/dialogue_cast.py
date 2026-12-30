"""Resolve persisted dialogue the same way for rendering and quote review."""

from __future__ import annotations

from collections.abc import Iterator
from dataclasses import dataclass
from typing import Any

from bundle.models import BundleError, Sentence
from bundle.models import ChapterFile
from draft_store import IndexedChapters, chapter_counts
from text.cast import ResolvedVoice, matching_override, resolve_speaker
from text.speakers import gender_hint_for


def resolve_dialogue_voice(
    cast: dict[str, Any], sentence: Sentence, chapter: int, *, emotion: str = "NEUTRAL"
) -> ResolvedVoice:
    quote = sentence.quote if isinstance(sentence.quote, dict) else {}
    chapter_key, block, number = (quote.get(key) for key in ("chapter", "block", "quote"))
    raw = sentence.speaker if isinstance(sentence.speaker, str) else ""
    return resolve_speaker(
        cast,
        raw_speaker=raw,
        gender=gender_hint_for(raw, sentence.text),
        chapter=chapter_key if type(chapter_key) is int else chapter,
        block=block if type(block) is int else None,
        quote=number if type(number) is int else None,
        text=sentence.text,
        emotion=emotion,
    )


@dataclass(frozen=True)
class DraftQuote:
    key: tuple[int, int, int]
    sentences: tuple[Sentence, ...]

    def voices(self, cast: dict[str, Any]) -> tuple[ResolvedVoice, ...]:
        return tuple(resolve_dialogue_voice(cast, s, self.key[0]) for s in self.sentences)

    def overridden(self, cast: dict[str, Any]) -> bool:
        chapter, block, quote = self.key
        return any(
            matching_override(cast, chapter=chapter, block=block, quote=quote, text=s.text)
            for s in self.sentences
        )

    def payload(self) -> dict[str, Any]:
        chapter, block, quote = self.key
        return {
            "chapter": chapter,
            "block": block,
            "quote": quote,
            "text": " ".join(" ".join(s.text for s in self.sentences).split()),
            "speaker": self.sentences[0].speaker or "unknown",
            "confidence": self.sentences[0].confidence,
        }


def draft_chapters(
    script: dict[str, Any] | None, *, number: int | None = None, dialogue_only: bool = False
) -> Iterator[dict]:
    chapters = (script or {}).get("chapters")
    if isinstance(chapters, IndexedChapters):
        for i, chapter_number in enumerate(chapters.numbers):
            if number is not None and chapter_number != number:
                continue
            if not dialogue_only or chapter_counts(chapters, i)[1]:
                yield chapters[i]
    elif isinstance(chapters, list):
        for chapter in chapters:
            if number is None or (isinstance(chapter, dict) and chapter.get("chapter") == number):
                yield chapter


def iter_draft_quotes(script: dict[str, Any] | None) -> Iterator[DraftQuote]:
    chapters = (script or {}).get("chapters")
    if isinstance(chapters, IndexedChapters):
        for chapter in draft_chapters(script, dialogue_only=True):
            yield from chapter_quotes([chapter])
    elif isinstance(chapters, list):
        yield from chapter_quotes(chapters)


def read_draft_quotes(script: dict[str, Any] | None) -> list[DraftQuote]:
    return list(iter_draft_quotes(script))


def chapter_quotes(chapters: list[dict]) -> list[DraftQuote]:
    grouped: dict[tuple[int, int, int], list[Sentence]] = {}
    for chapter in chapters:
        if not isinstance(chapter, dict):
            continue
        for block in chapter.get("blocks") or []:
            if not isinstance(block, dict):
                continue
            for data in block.get("sentences") or []:
                if not isinstance(data, dict) or data.get("kind") != "dialogue":
                    continue
                try:
                    sentence = Sentence.from_dict(data)
                except BundleError:
                    continue
                if sentence.quote:
                    key = sentence.quote
                    grouped.setdefault((key["chapter"], key["block"], key["quote"]), []).append(
                        sentence
                    )
    return [DraftQuote(key, tuple(sentences)) for key, sentences in sorted(grouped.items())]


def context_quotes(
    script: dict[str, Any],
    cast: dict[str, Any],
    eligible: bool,
    target: tuple[int, int, int] | None,
) -> Iterator[tuple[DraftQuote, dict[str, str], str]]:
    for chapter_data in draft_chapters(
        script, number=target[0] if target else None, dialogue_only=True
    ):
        chapter = ChapterFile.from_dict(chapter_data)
        blocks = chapter.blocks or []
        paragraphs = ["".join(sentence.text for sentence in block.sentences) for block in blocks]
        for index, block in enumerate(blocks):
            if target and block.id != target[1]:
                continue
            quotes: dict[int, list[Sentence]] = {}
            for sentence in block.sentences:
                if sentence.kind == "dialogue" and sentence.quote:
                    number = sentence.quote.get("quote")
                    if type(number) is int and number > 0:
                        quotes.setdefault(number, []).append(sentence)
            for number, sentences in quotes.items():
                if eligible and any(sentence.confidence != "low" for sentence in sentences):
                    continue
                quote = DraftQuote((chapter.chapter, block.id, number), tuple(sentences))
                if (target and quote.key != target) or (eligible and quote.overridden(cast)):
                    continue
                excerpt = "".join(sentence.text for sentence in sentences).strip()
                if eligible and (not excerpt or len(excerpt) > 1200):
                    continue
                context = {
                    "previous_paragraph": paragraphs[index - 1][-650:] if index > 0 else "",
                    "target_paragraph": paragraphs[index][:1200],
                    "target_quote": excerpt[:1200],
                    "next_paragraph": paragraphs[index + 1][:650]
                    if index + 1 < len(blocks)
                    else "",
                }
                nearby = []
                for pos in range(max(0, index - 1), min(len(blocks), index + 2)):
                    narration = "".join(
                        s.text if s.kind == "narration" else " " * len(s.text)
                        for s in blocks[pos].sentences
                    )
                    limit = 1200 if pos == index else 650
                    nearby.append(narration[-limit:] if pos < index else narration[:limit])
                yield quote, context, "\n".join(nearby)


def eligible_quotes(script, cast, target=None):
    return context_quotes(script, cast, True, target)
