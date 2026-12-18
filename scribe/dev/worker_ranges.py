"""Audit the packaged 20-chapter series after bench_range.py finishes.

Run from scribe/ with python -m dev.worker_ranges ROOT --ffmpeg PATH.
Decode after timing. The overlap export has been replaced by the edit.
"""

import argparse
import hashlib
import json
import subprocess
from pathlib import Path

from dev.range_report import report


def read(path):
    return json.loads(path.read_bytes())


def edit_gap(overlap, edit, events):
    """Seconds from the last synthesis to publication and the next measured click."""
    times = overlap["times"]
    end = max(
        row["end"]
        for row in events
        if row["name"] == "synthesis"
        and times["start"] <= row["start"] <= row["end"] <= times["export"]
    )
    if edit["times"]["start"] < times["end"]:
        raise ValueError("Edit started before overlap validation finished")
    return {
        "synth_to_export_s": round(times["export"] - end, 4),
        "synth_to_edit_click_s": round(edit["times"]["start"] - end, 4),
    }


def chapter_audio(workspace, result, ffmpeg):
    bundle = workspace / "bundles" / result["bundle_id"]
    (item,) = (c for c in read(bundle / "manifest.json")["chapters"] if c["source_index"] == 215)
    raw = subprocess.check_output(
        [ffmpeg, "-v", "error", "-xerror", "-i", bundle / item["audio"], "-f", "s16le", "-"],
        timeout=120,
    )
    if not raw or not any(raw):
        raise ValueError(f"Empty or silent audio in {bundle}")
    return {"samples": len(raw) // 2, "pcm_sha256": hashlib.sha256(raw).hexdigest()}


def audit(root, ffmpeg):
    data = report(root)
    for device in ("cpu", "auto"):
        groups = data["runs"]
        edits = groups[f"{device}-20-edit"]
        if len(edits) < 5:
            raise ValueError("Need at least five complete desktop trials per device")
        references = {}
        for row in edits:
            workspace = root / f"{row['trial']}-{device}-20"
            results = {
                case: read(workspace / f"{case}.json")
                for case in ("cold", "warm", "overlap", "edit")
            }
            cold, warm, overlap, edit = results.values()
            if cold["text_timing_sha256"] != warm["text_timing_sha256"]:
                raise ValueError(f"Warm timing or text drift in {workspace}")
            events = (
                json.loads(line)
                for path in (workspace / "trace").glob("*.jsonl")
                for line in path.read_bytes().splitlines()
            )
            row.update(edit_gap(overlap, edit, events))
            row["chapter_215"] = {
                case: chapter_audio(workspace, results[case], ffmpeg) for case in ("cold", "edit")
            }
            if row["chapter_215"]["cold"] == row["chapter_215"]["edit"]:
                raise ValueError(f"Edit left speech unchanged in {workspace}")
            for case, result in results.items():
                bounds = result["boundaries_ms"]
                first = references.setdefault(case, bounds)
                row.setdefault("max_boundary_delta_ms", {})[case] = max(
                    abs(a - b) for a, b in zip(first, bounds, strict=True)
                )
    return data


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    parser.add_argument("--ffmpeg", required=True, type=Path)
    args = parser.parse_args()
    data = audit(args.root, args.ffmpeg)
    with (args.root / "worker-ranges.jsonl").open("w", encoding="utf-8") as output:
        print(json.dumps({"input": data["input"]}), file=output)
        for case, rows in data["runs"].items():
            for row in rows:
                print(json.dumps(dict(case=case, **row)), file=output)
