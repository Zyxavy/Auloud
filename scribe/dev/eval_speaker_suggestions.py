"""Score the production Ollama suggestion path on the reviewed dialogue anchors."""

from __future__ import annotations

import argparse
import hashlib
import json
import logging
import shutil
from pathlib import Path
from statistics import median, quantiles

from dev.eval_speakers import (
    GoldEntry,
    canonical_entries,
    default_gold_dir,
    gold_fingerprint,
    load_gold_entries,
    resolved_predictions,
)
from dev.speaker_names import canonicalize, load_names
from text.attribution import ATTRIBUTION_RULES_VERSION
from text.cast import CHARACTERS_KEY, read_cast, validate_cast
from text.dialogue_cast import read_draft_quotes
from text.speaker_suggestions import suggest_speakers


def evaluate_book(
    entries: list[GoldEntry],
    lookup: dict[str, str],
    draft: Path,
    output: Path,
    model: str,
    *,
    reviewed_cast: Path | None = None,
) -> dict:
    book = entries[0].book

    def label(speaker: str) -> str:
        return canonicalize(speaker, lookup).casefold()

    cast_path = reviewed_cast or draft / "cast.yaml"
    cast = read_cast(cast_path)
    errors = validate_cast(cast)
    if errors:
        raise ValueError(errors[0])
    if cast.get("overrides"):
        raise ValueError(f"{book}: use a cast without manual quote labels for evaluation")
    candidates = {label(speaker) for speaker in cast[CHARACTERS_KEY]}
    script = json.loads((draft / "script.json").read_text(encoding="utf-8"))
    chapters = {entry.chapter for entry in entries}
    script["chapters"] = [c for c in script["chapters"] if c["chapter"] in chapters]
    sample = output / book
    sample.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(cast_path, sample / "cast.yaml")
    sample_script = sample / "script.json"
    sample_script.write_text(json.dumps(script, ensure_ascii=False), encoding="utf-8")

    stored = {
        (book, *quote.key): (label(quote.voices(cast)[0].character), quote.sentences[0].confidence)
        for quote in read_draft_quotes(script)
    }

    rules = resolved_predictions(sample_script, book, cast_path)
    if unmatched := [e.key for e in entries if e.key not in rules or e.key not in stored]:
        raise ValueError(f"{book} has {len(unmatched)} unmatched gold anchors")
    print(f"{book}: requesting suggestions for the gold chapters", flush=True)
    proposals = suggest_speakers(sample, model=model, limit=1000)
    (sample / "proposals.json").write_text(
        json.dumps(proposals, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    by_key = {(book, p["chapter"], p["block"], p["quote"]): p for p in proposals}
    counts = dict.fromkeys(
        (
            "certain",
            "uncertain",
            "baseline_correct",
            "baseline_high",
            "baseline_high_correct",
            "draft_correct",
            "draft_high",
            "draft_high_correct",
            "eligible",
            "eligible_in_cast",
            "eligible_gold_excluded_by_cast",
            "eligible_corrected_high",
            "eligible_rule_disagreements",
            "suggested",
            "abstained",
            "suggestion_correct",
            "changed",
            "fixed",
            "regressed",
            "wrong_to_wrong",
            "draft_correct_after",
            "corrected_non_high_after",
            "raw_suggested",
            "raw_correct",
            "raw_fixed",
            "raw_regressed",
            "blocked_by_evidence",
        ),
        0,
    )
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
            if proposal["model_speaker"] is not None:
                raw = label(proposal["model_speaker"])
                counts["raw_suggested"] += 1
                counts["raw_correct"] += raw == truth
                counts["raw_fixed"] += raw == truth and current != truth
                counts["raw_regressed"] += raw != truth and current == truth
                counts["blocked_by_evidence"] += proposal["suggested_speaker"] is None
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
    assert counts["raw_suggested"] == counts["suggested"] + counts["blocked_by_evidence"]
    assert counts["changed"] == counts["fixed"] + counts["regressed"] + counts["wrong_to_wrong"]
    net_fixes = counts["fixed"] - counts["regressed"]
    assert counts["draft_correct_after"] == counts["draft_correct"] + net_fixes
    latencies = [p["elapsed_ms"] for p in proposals]
    return {
        **counts,
        "cast_sha256": hashlib.sha256(cast_path.read_bytes()).hexdigest(),
        "candidates": sorted(cast[CHARACTERS_KEY]),
        "requests_all_chapter_quotes": len(proposals),
        "latency_ms_median": median(latencies) if latencies else None,
        "latency_ms_p95": round(quantiles(latencies, n=20, method="inclusive")[18])
        if len(latencies) > 1
        else None,
        "latency_ms_first": latencies[0] if latencies else None,
        "latency_ms_total": sum(latencies),
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", required=True)
    parser.add_argument("--work-root", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument(
        "--reviewed-casts",
        type=Path,
        help="Use <book-id>.yaml from this directory instead of the draft casts.",
    )
    args = parser.parse_args()
    logging.basicConfig(level=logging.ERROR)
    entries, _ = load_gold_entries(default_gold_dir())
    lookups = {
        book: load_names(default_gold_dir() / "names" / f"{book}.yaml", book)
        for book in sorted({entry.book for entry in entries})
    }
    report = {
        "model": args.model,
        "rules_version": ATTRIBUTION_RULES_VERSION,
        "cast_source": "reviewed" if args.reviewed_casts else "draft",
        "gold_fingerprint": gold_fingerprint(canonical_entries(entries, lookups)),
        "books": {},
    }
    for book, lookup in lookups.items():
        (script,) = (args.work_root / book / "work").glob("*/script.json")
        report["books"][book] = evaluate_book(
            [entry for entry in entries if entry.book == book],
            lookup,
            script.parent,
            args.output,
            args.model,
            reviewed_cast=args.reviewed_casts / f"{book}.yaml" if args.reviewed_casts else None,
        )
        (args.output / "metrics.json").write_text(
            json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )


if __name__ == "__main__":
    main()
