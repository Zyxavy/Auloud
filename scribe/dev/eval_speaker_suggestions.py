"""Score the production Ollama suggestion path on the reviewed dialogue anchors."""

from __future__ import annotations

import argparse
import json
import logging
import shutil
from pathlib import Path
from statistics import median, quantiles

from bundle.models import ChapterFile
from dev.eval_speakers import (
    GoldEntry,
    canonical_entries,
    default_gold_dir,
    gold_fingerprint,
    load_gold_entries,
    resolved_predictions,
)
from dev.speaker_names import canonicalize, load_names
from text.cast import CHARACTERS_KEY, read_cast, resolve_speaker
from text.speaker_suggestions import suggest_speakers
from text.speakers import gender_hint_for


def evaluate_book(
    entries: list[GoldEntry], lookup: dict[str, str], draft: Path, output: Path, model: str,
) -> dict:
    book = entries[0].book

    def label(speaker: str) -> str:
        return canonicalize(speaker, lookup).casefold()

    cast_path = draft / "cast.yaml"
    cast = read_cast(cast_path)
    candidates = {label(speaker) for speaker in cast[CHARACTERS_KEY]}
    script = json.loads((draft / "script.json").read_text(encoding="utf-8"))
    chapters = {entry.chapter for entry in entries}
    script["chapters"] = [c for c in script["chapters"] if c["chapter"] in chapters]
    sample = output / book
    sample.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(cast_path, sample / "cast.yaml")
    sample_script = sample / "script.json"
    sample_script.write_text(json.dumps(script, ensure_ascii=False), encoding="utf-8")

    stored = {}
    for data in script["chapters"]:
        chapter = ChapterFile.from_dict(data)
        for block in chapter.blocks or []:
            for sentence in block.sentences:
                if sentence.kind != "dialogue" or not sentence.quote:
                    continue
                quote = sentence.quote["quote"]
                key = (book, chapter.chapter, block.id, quote)
                if key not in stored:
                    speaker = resolve_speaker(
                        cast, chapter=chapter.chapter, block=block.id, quote=quote,
                        raw_speaker=sentence.speaker, text=sentence.text,
                        gender=gender_hint_for(sentence.speaker, sentence.text),
                    )
                    stored[key] = label(speaker.character), sentence.confidence

    rules = resolved_predictions(draft / "script.json", book, cast_path)
    if unmatched := [e.key for e in entries if e.key not in rules or e.key not in stored]:
        raise ValueError(f"{book} has {len(unmatched)} unmatched gold anchors")
    print(f"{book}: requesting suggestions for the gold chapters", flush=True)
    proposals = suggest_speakers(sample, model=model, limit=1000)
    (sample / "proposals.json").write_text(
        json.dumps(proposals, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    by_key = {(book, p["chapter"], p["block"], p["quote"]): p for p in proposals}
    counts = dict.fromkeys((
        "certain", "uncertain", "baseline_correct", "baseline_high", "baseline_high_correct",
        "draft_correct", "draft_high", "draft_high_correct", "eligible", "eligible_in_cast",
        "eligible_gold_excluded_by_cast", "eligible_corrected_high", "eligible_rule_disagreements",
        "suggested", "abstained", "suggestion_correct", "changed", "fixed", "regressed",
        "wrong_to_wrong", "draft_correct_after", "corrected_non_high_after",
    ), 0)
    for entry in entries:
        if entry.uncertain:
            counts["uncertain"] += 1
            continue
        counts["certain"] += 1
        truth = label(entry.speaker)
        original, level, _ = rules[entry.key]
        original = label(original)
        current, draft_level = stored[entry.key]
        counts["baseline_correct"] += original == truth
        counts["baseline_high"] += level == "high"
        counts["baseline_high_correct"] += level == "high" and original == truth
        counts["draft_correct"] += current == truth
        counts["draft_high"] += draft_level == "high"
        counts["draft_high_correct"] += draft_level == "high" and current == truth
        proposal = by_key.get(entry.key)
        replacement = None
        if proposal is not None:
            assert draft_level == "low" and label(proposal["rule_speaker"]) == current
            counts["eligible"] += 1
            counts["eligible_in_cast"] += truth in candidates
            counts["eligible_gold_excluded_by_cast"] += truth not in candidates
            counts["eligible_corrected_high"] += level == "high"
            counts["eligible_rule_disagreements"] += current != original
            if proposal["suggested_speaker"] is not None:
                replacement = label(proposal["suggested_speaker"])
                counts["suggested"] += 1
                counts["suggestion_correct"] += replacement == truth
            else:
                counts["abstained"] += 1
        changed = replacement is not None and replacement != current
        counts["changed"] += changed
        counts["fixed"] += changed and current != truth and replacement == truth
        counts["regressed"] += changed and current == truth and replacement != truth
        counts["wrong_to_wrong"] += changed and current != truth and replacement != truth
        counts["draft_correct_after"] += (replacement if changed else current) == truth
        corrected_next = replacement if changed and level != "high" else original
        counts["corrected_non_high_after"] += corrected_next == truth

    assert counts["eligible"] == counts["suggested"] + counts["abstained"]
    assert counts["changed"] == counts["fixed"] + counts["regressed"] + counts["wrong_to_wrong"]
    net_fixes = counts["fixed"] - counts["regressed"]
    assert counts["draft_correct_after"] == counts["draft_correct"] + net_fixes
    latencies = [p["elapsed_ms"] for p in proposals]
    return {
        **counts,
        "candidates": sorted(cast[CHARACTERS_KEY]),
        "requests_all_chapter_quotes": len(proposals),
        "latency_ms_median": median(latencies) if latencies else None,
        "latency_ms_p95": round(quantiles(latencies, n=20, method="inclusive")[18])
        if len(latencies) > 1 else None,
        "latency_ms_first": latencies[0] if latencies else None,
        "latency_ms_total": sum(latencies),
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", required=True)
    parser.add_argument("--work-root", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    logging.basicConfig(level=logging.ERROR)
    entries, _ = load_gold_entries(default_gold_dir())
    lookups = {
        book: load_names(default_gold_dir() / "names" / f"{book}.yaml", book)
        for book in sorted({entry.book for entry in entries})
    }
    report = {
        "model": args.model,
        "gold_fingerprint": gold_fingerprint(canonical_entries(entries, lookups)),
        "books": {},
    }
    for book, lookup in lookups.items():
        (script,) = (args.work_root / book / "work").glob("*/script.json")
        report["books"][book] = evaluate_book(
            [entry for entry in entries if entry.book == book], lookup, script.parent,
            args.output, args.model,
        )
        (args.output / "metrics.json").write_text(
            json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )


if __name__ == "__main__":
    main()
