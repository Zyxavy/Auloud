"""Validate and summarize paired eager/lazy discovery benchmark captures."""

import argparse
import json
import math
import re
import sys
from pathlib import Path
from statistics import median

MARKER = "INSTRUMENTATION_STATUS: performanceMeasurements="
PDF_PAGES_PER_CHAPTER = 20
DEFAULT_PAIRS = 5
DEFAULT_FORMATS = ("epub", "pdf")
DEFAULT_COUNTS = (20, 100)
VALID_FORMATS = frozenset(DEFAULT_FORMATS)
OK_LINE = re.compile(r"^OK \(([1-9]\d*) tests?\)$")
FAILURE_PREFIXES = (
    "INSTRUMENTATION_FAILED:",
    "INSTRUMENTATION_ABORTED:",
    "INSTRUMENTATION_RESULT: shortMsg=",
    "INSTRUMENTATION_RESULT: longMsg=",
    "INSTRUMENTATION_STATUS: stack=",
    "INSTRUMENTATION_STATUS: Error=",
)

RECORD_KEYS = (
    "benchmark",
    "format",
    "side",
    "pair",
    "order",
    "count",
    "chapters",
    "words",
    "sentences",
    "dialogue_sentences",
    "first_ms",
    "complete_ms",
    "split_ms",
    "tag_ms",
    "split_tag_ms",
    "first_split_tag_ms",
    "pss_start_kb",
    "pss_peak_kb",
    "samples",
)
DURATION_KEYS = (
    "first_ms",
    "complete_ms",
    "split_ms",
    "tag_ms",
    "split_tag_ms",
    "first_split_tag_ms",
)
SUMMARY_KEYS = (*DURATION_KEYS, "pss_start_kb", "pss_peak_kb")


def _is_int(value):
    return isinstance(value, int) and not isinstance(value, bool)


def _is_pos_finite(value):
    return (
        isinstance(value, (int, float))
        and not isinstance(value, bool)
        and math.isfinite(value)
        and value > 0
    )


def _reject_constant(token):
    raise ValueError(f"Non-finite JSON constant: {token}")


def _loads_object(payload):
    row = json.loads(payload, parse_constant=_reject_constant)
    if not isinstance(row, dict):
        raise ValueError("Expected JSON object measurement")
    return row


def _parse_int_after_colon(line, label):
    try:
        return int(line.partition(":")[2].strip())
    except ValueError as exc:
        raise ValueError(f"Invalid {label}: {line}") from exc


def _expected_side(pair, order):
    return ("eager", "lazy")[order - 1] if pair % 2 else ("lazy", "eager")[order - 1]


def _expected_chapters(fmt, count):
    return count if fmt == "epub" else math.ceil(count / PDF_PAGES_PER_CHAPTER)


def _dist(values):
    return {"median": median(values), "min": min(values), "max": max(values)}


def parse_records(text):
    """Extract measurement dicts from raw JSONL or `am instrument -w -r` output."""
    lines = text.lstrip("\ufeff").splitlines()
    non_empty = [line.strip() for line in lines if line.strip()]
    if not non_empty:
        raise ValueError("Empty benchmark input")
    if all(line.startswith("{") for line in non_empty):
        return [_loads_object(line) for line in non_empty]

    records = []
    ok_count = 0
    code_count = 0
    saw_raw = False
    active_after_code = False

    for raw_line in lines:
        line = raw_line.strip()
        if not line:
            continue
        if line == "FAILURES!!!" or line.startswith(FAILURE_PREFIXES) or "Process crashed." in line:
            raise ValueError(f"Instrumentation failed: {line}")
        if line.startswith("INSTRUMENTATION_STATUS_CODE:"):
            saw_raw = True
            active_after_code = True
            if _parse_int_after_colon(line, "status code") < 0:
                raise ValueError(f"Instrumentation status failed: {line}")
            continue
        if line.startswith("INSTRUMENTATION_CODE:"):
            saw_raw = True
            result_code = _parse_int_after_colon(line, "result code")
            if result_code != -1:
                raise ValueError(f"Instrumentation exited with code {result_code}")
            code_count += 1
            active_after_code = False
            continue
        if line.startswith("INSTRUMENTATION_RESULT:"):
            saw_raw = True
            active_after_code = True
        elif line.startswith("INSTRUMENTATION_STATUS:"):
            active_after_code = True

        if MARKER in raw_line:
            records.append(_loads_object(raw_line.partition(MARKER)[2].strip()))
            continue
        if "performanceMeasurements=" in raw_line:
            raise ValueError("Malformed performanceMeasurements line")
        if OK_LINE.match(line):
            ok_count += 1

    if ok_count < 1:
        raise ValueError("Instrumentation did not report OK")
    if saw_raw and (code_count != ok_count or active_after_code):
        raise ValueError("Incomplete or failed raw instrumentation stream")
    if not records:
        raise ValueError("No performanceMeasurements records found")
    return records


def validate_records(
    records,
    pairs=DEFAULT_PAIRS,
    formats=DEFAULT_FORMATS,
    counts=DEFAULT_COUNTS,
):
    """Validate and normalize discovery benchmark rows."""
    if not _is_int(pairs) or pairs < 1:
        raise ValueError("Expected positive pair count")
    fmt_tuple = tuple(formats)
    cnt_tuple = tuple(counts)
    if (
        not fmt_tuple
        or len(set(fmt_tuple)) != len(fmt_tuple)
        or any(fmt not in VALID_FORMATS for fmt in fmt_tuple)
    ):
        raise ValueError("Expected unique epub/pdf formats")
    if (
        not cnt_tuple
        or len(set(cnt_tuple)) != len(cnt_tuple)
        or any(not _is_int(count) or count < 1 for count in cnt_tuple)
    ):
        raise ValueError("Expected unique positive counts")

    expected_workloads = {(fmt, count) for fmt in fmt_tuple for count in cnt_tuple}
    groups = {key: [] for key in expected_workloads}
    seen_slots = set()

    for row in records:
        if not isinstance(row, dict) or not all(k in row for k in RECORD_KEYS):
            raise ValueError("Partial or malformed measurement record")
        if row["benchmark"] != "discovery":
            raise ValueError(f"Unexpected benchmark: {row['benchmark']!r}")
        fmt, side, pair, order, count = (
            row["format"],
            row["side"],
            row["pair"],
            row["order"],
            row["count"],
        )
        if not isinstance(fmt, str) or not _is_int(count) or (fmt, count) not in expected_workloads:
            raise ValueError(f"Unexpected workload: {(fmt, count)!r}")
        if side not in ("eager", "lazy"):
            raise ValueError(f"Invalid side: {side!r}")
        if not (_is_int(pair) and 1 <= pair <= pairs) or not (_is_int(order) and order in (1, 2)):
            raise ValueError(f"Invalid pair/order: {(pair, order)!r}")
        if side != _expected_side(pair, order):
            raise ValueError(f"Invalid eager/lazy alternation at pair={pair} order={order}")

        slot_key = (fmt, count, pair, order)
        if slot_key in seen_slots:
            raise ValueError(f"Duplicate measurement for {(fmt, count, pair, side)}")
        seen_slots.add(slot_key)

        chapters, words, sentences, dialogue = (
            row["chapters"],
            row["words"],
            row["sentences"],
            row["dialogue_sentences"],
        )
        if (
            not _is_int(chapters)
            or chapters != _expected_chapters(fmt, count)
            or not (_is_int(words) and words > 0)
            or not (_is_int(sentences) and sentences > 0)
            or not (_is_int(dialogue) and 0 < dialogue <= sentences)
        ):
            raise ValueError(f"Invalid workload counts for {fmt} count={count}")

        if any(not _is_pos_finite(row[k]) for k in DURATION_KEYS):
            raise ValueError(f"Non-positive or non-finite duration for {fmt} count={count}")
        if (
            row["first_ms"] > row["complete_ms"]
            or row["first_split_tag_ms"] > row["split_tag_ms"]
            or row["split_ms"] + row["tag_ms"] > row["split_tag_ms"] + 1e-6
        ):
            raise ValueError(f"Implausible duration ordering for {fmt} count={count}")

        pss_start, pss_peak, samples = row["pss_start_kb"], row["pss_peak_kb"], row["samples"]
        if (
            not (_is_int(pss_start) and pss_start > 0)
            or not (_is_int(pss_peak) and pss_peak >= pss_start)
            or not (_is_int(samples) and samples >= 2)
        ):
            raise ValueError(f"Invalid PSS sampling for {fmt} count={count}")

        groups[(fmt, count)].append({k: row[k] for k in RECORD_KEYS})

    schedule = [
        (pair, slot, _expected_side(pair, slot)) for pair in range(1, pairs + 1) for slot in (1, 2)
    ]
    normalized = []
    for count in cnt_tuple:
        for fmt in fmt_tuple:
            group = groups[(fmt, count)]
            if [(r["pair"], r["order"], r["side"]) for r in group] != schedule:
                raise ValueError(f"Incomplete or out-of-order pairs for {fmt} count={count}")
            parity = {
                (r["chapters"], r["words"], r["sentences"], r["dialogue_sentences"]) for r in group
            }
            if len(parity) != 1:
                raise ValueError(f"Workload parity mismatch for {fmt} count={count}")
            normalized.extend(group)
    return normalized


def format_jsonl(records):
    """Serialize validated records as compact JSONL without machine paths."""
    return "".join(json.dumps(row, separators=(",", ":")) + "\n" for row in records)


def _build_report(normalized, pairs, formats, counts):
    workloads = {}
    for fmt in formats:
        for count in counts:
            rows = [r for r in normalized if r["format"] == fmt and r["count"] == count]
            by_side = {side: [r for r in rows if r["side"] == side] for side in ("eager", "lazy")}
            paired_rows = list(zip(by_side["eager"], by_side["lazy"]))
            sample = rows[0]
            workloads[f"{fmt}_{count}"] = {
                "format": fmt,
                "count": count,
                "chapters": sample["chapters"],
                "words": sample["words"],
                "sentences": sample["sentences"],
                "dialogue_sentences": sample["dialogue_sentences"],
                "eager": {key: _dist([r[key] for r in by_side["eager"]]) for key in SUMMARY_KEYS},
                "lazy": {key: _dist([r[key] for r in by_side["lazy"]]) for key in SUMMARY_KEYS},
                "paired": {
                    "pairs": pairs,
                    "lazy_first_wins": sum(
                        lazy["first_ms"] < eager["first_ms"] for eager, lazy in paired_rows
                    ),
                    "eager_first_wins": sum(
                        eager["first_ms"] < lazy["first_ms"] for eager, lazy in paired_rows
                    ),
                    "first_ties": sum(
                        lazy["first_ms"] == eager["first_ms"] for eager, lazy in paired_rows
                    ),
                    "lazy_minus_eager_first_ms": _dist(
                        [lazy["first_ms"] - eager["first_ms"] for eager, lazy in paired_rows]
                    ),
                    "eager_over_lazy_first_x": _dist(
                        [eager["first_ms"] / lazy["first_ms"] for eager, lazy in paired_rows]
                    ),
                    "lazy_minus_eager_complete_ms": _dist(
                        [lazy["complete_ms"] - eager["complete_ms"] for eager, lazy in paired_rows]
                    ),
                    "lazy_minus_eager_pss_peak_kb": _dist(
                        [lazy["pss_peak_kb"] - eager["pss_peak_kb"] for eager, lazy in paired_rows]
                    ),
                },
            }
    return {
        "benchmark": "discovery",
        "pairs": pairs,
        "formats": list(formats),
        "counts": list(counts),
        "records": len(normalized),
        "workloads": workloads,
    }


def summarize_records(
    records,
    pairs=DEFAULT_PAIRS,
    formats=DEFAULT_FORMATS,
    counts=DEFAULT_COUNTS,
):
    """Validate records and build the JSON summary report."""
    fmt_tuple = tuple(formats)
    cnt_tuple = tuple(counts)
    normalized = validate_records(records, pairs=pairs, formats=fmt_tuple, counts=cnt_tuple)
    return _build_report(normalized, pairs, fmt_tuple, cnt_tuple)


def summarize(
    text,
    pairs=DEFAULT_PAIRS,
    formats=DEFAULT_FORMATS,
    counts=DEFAULT_COUNTS,
):
    """Parse raw text (`am instrument -w -r` or JSONL), validate, and summarize."""
    return summarize_records(parse_records(text), pairs=pairs, formats=formats, counts=counts)


def _parse_formats(raw):
    items = tuple(part.strip().lower() for part in raw.split(",") if part.strip())
    if not items:
        raise argparse.ArgumentTypeError("Expected at least one format")
    return items


def _parse_counts(raw):
    try:
        items = tuple(int(part.strip()) for part in raw.split(",") if part.strip())
    except ValueError as exc:
        raise argparse.ArgumentTypeError("Expected comma-separated integers") from exc
    if not items:
        raise argparse.ArgumentTypeError("Expected at least one count")
    return items


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "source",
        help="Path to `am instrument -w -r` capture or raw JSONL, or '-' for stdin",
    )
    parser.add_argument("--pairs", type=int, default=DEFAULT_PAIRS)
    parser.add_argument("--formats", type=_parse_formats, default=DEFAULT_FORMATS)
    parser.add_argument("--counts", type=_parse_counts, default=DEFAULT_COUNTS)
    parser.add_argument(
        "--save-jsonl",
        type=Path,
        default=None,
        help="Write validated normalized raw JSONL without machine paths",
    )
    args = parser.parse_args(argv)

    try:
        raw_text = (
            sys.stdin.read()
            if args.source == "-"
            else Path(args.source).read_text(encoding="utf-8-sig")
        )
        normalized = validate_records(
            parse_records(raw_text),
            pairs=args.pairs,
            formats=args.formats,
            counts=args.counts,
        )
        report = _build_report(normalized, args.pairs, args.formats, args.counts)
        if args.save_jsonl is not None:
            args.save_jsonl.parent.mkdir(parents=True, exist_ok=True)
            args.save_jsonl.write_text(format_jsonl(normalized), encoding="utf-8", newline="\n")
    except (OSError, ValueError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1

    print(json.dumps(report, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
