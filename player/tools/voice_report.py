"""Summarize extracted voice-benchmark JSONL trials into median/range JSON."""

import argparse
import json
import math
from pathlib import Path
from statistics import median

SCALAR_KEYS = ("load_ms", "pss_start_kb", "pss_peak_kb", "pss_after_kb")
THERMAL_KEYS = ("thermal_start", "thermal_end")
TRIAL_KEYS = ("pack", "threads", "trial", *SCALAR_KEYS, *THERMAL_KEYS, "calls")
THREAD_LIMITS = {"system": (0,), "piper": (2,)}


def _is_int(v):
    return isinstance(v, int) and not isinstance(v, bool)


def _is_num(v):
    return isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v)


def _dist(values):
    return (
        {"median": median(values), "min": min(values), "max": max(values)}
        if values
        else None
    )


def _speed(calls):
    return sum(c["samples"] / c["hz"] for c in calls) / (
        sum(c["ms"] for c in calls) / 1000.0
    )


def _parse_trial(line, trials):
    row = json.loads(line)
    if not isinstance(row, dict) or not all(k in row for k in TRIAL_KEYS):
        raise ValueError("Malformed trial record")
    pack, calls = row["pack"], row["calls"]
    pss = (row["pss_start_kb"], row["pss_peak_kb"], row["pss_after_kb"])
    t = row["threads"]
    valid_threads = (
        isinstance(pack, str)
        and _is_int(t)
        and t in THREAD_LIMITS.get(pack, range(1, 5))
    )
    if (
        not (valid_threads and pack.strip())
        or not (_is_int(row["trial"]) and 1 <= row["trial"] <= trials)
        or not (_is_num(row["load_ms"]) and row["load_ms"] > 0)
        or not (
            all(_is_int(v) and v > 0 for v in pss)
            and pss[0] <= pss[1]
            and pss[2] <= pss[1]
        )
        or not all(_is_int(row[k]) and row[k] >= -1 for k in THERMAL_KEYS)
        or not (isinstance(calls, list) and len(calls) >= 3)
    ):
        raise ValueError("Invalid trial measurement")
    for c in calls:
        if (
            not (
                isinstance(c, dict)
                and all(k in c for k in ("voice", "ms", "samples", "hz"))
            )
            or not (isinstance(c["voice"], str) and c["voice"].strip())
            or not (_is_num(c["ms"]) and c["ms"] > 0)
            or not (
                _is_int(c["samples"])
                and c["samples"] > 0
                and _is_int(c["hz"])
                and c["hz"] > 0
            )
        ):
            raise ValueError("Invalid call measurement")
    if row["load_ms"] > calls[0]["ms"]:
        raise ValueError("load_ms exceeds cold call ms")
    return row


def summarize(text, trials):
    if not _is_int(trials) or trials < 1:
        raise ValueError("Expected positive trial count")
    groups = {}
    passages = {}
    for line in text.splitlines():
        if not line.strip():
            continue
        row = _parse_trial(line, trials)
        lines = row.get("lines")
        if "lines" in row and (
            not isinstance(lines, list)
            or len(lines) != 48
            or len(row["calls"]) != 49
            or not all(isinstance(s, str) and s.strip() for s in lines)
            or len(set(lines)) != 48
        ):
            raise ValueError("Invalid varied passage")
        if passages.setdefault(row["trial"], lines) != lines:
            raise ValueError("Mismatched passages within a trial")
        group = groups.setdefault((row["pack"], row["threads"]), {})
        if row["trial"] in group:
            raise ValueError("Duplicate trial measurement")
        group[row["trial"]] = row
    if not groups:
        raise ValueError("No trial measurements found")
    if any(passages.values()):
        unique = {s for lines in passages.values() if lines for s in lines}
        if len(unique) != 48 * len(passages):
            raise ValueError("Mixed or repeated passages")
    expected, out = set(range(1, trials + 1)), []
    for (pack, threads), group in sorted(groups.items()):
        if set(group) != expected:
            raise ValueError(f"Incomplete trials for {(pack, threads)}")
        rows = [group[i] for i in range(1, trials + 1)]
        if len({tuple((c["voice"], c["hz"]) for c in r["calls"]) for r in rows}) != 1:
            raise ValueError(f"Mismatched voice/rate sequence for {(pack, threads)}")
        same_ms, changed_ms, warm_s, first_s, last_s = [], [], [], [], []
        pair_deltas = []
        for row in rows:
            calls, warm = row["calls"], row["calls"][1:]
            half = len(warm) // 2
            warm_s.append(_speed(warm))
            if len(warm) % 8 == 0:
                first_s.append(_speed(warm[:half]))
                last_s.append(_speed(warm[half:]))
            if "lines" not in row and len(warm) % 4 == 0:
                pair_deltas.append(
                    median(a["ms"] - b["ms"] for a, b in zip(warm[::2], warm[1::2]))
                )
            for prev, curr in zip(calls, warm):
                (same_ms if curr["voice"] == prev["voice"] else changed_ms).append(
                    curr["ms"]
                )
        fc = rows[0]["calls"]
        out.append(
            {
                "pack": pack,
                "threads": threads,
                "passage": "varied" if "lines" in rows[0] else "repeated",
                "first_minus_repeat_ms": _dist(pair_deltas),
                "warm_calls": len(fc) - 1,
                "voices": list(dict.fromkeys(c["voice"] for c in fc)),
                "hz": list(dict.fromkeys(c["hz"] for c in fc)),
                "first_complete_pcm_ms": _dist([r["calls"][0]["ms"] for r in rows]),
                **{k: _dist([r[k] for r in rows]) for k in SCALAR_KEYS},
                "warm_speed_x": _dist(warm_s),
                "first_half_warm_speed_x": _dist(first_s),
                "last_half_warm_speed_x": _dist(last_s),
                "same_voice_ms": _dist(same_ms),
                "changed_voice_ms": _dist(changed_ms),
                **{k: _dist([r[k] for r in rows if r[k] >= 0]) for k in THERMAL_KEYS},
            }
        )
    return {"trials": trials, "groups": out}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jsonl", type=Path)
    parser.add_argument("--trials", type=int, default=5)
    args = parser.parse_args()
    print(
        json.dumps(
            summarize(args.jsonl.read_text(encoding="utf-8-sig"), args.trials), indent=2
        )
    )
