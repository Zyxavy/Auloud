"""Resolve persisted dialogue the same way for rendering and quote review."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any

from bundle.models import BundleError, Sentence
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


def read_draft_quotes(script: dict[str, Any] | None) -> list[DraftQuote]:
    grouped: dict[tuple[int, int, int], list[Sentence]] = {}
    chapters = (script or {}).get("chapters")
    if not isinstance(chapters, list):
        return []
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
