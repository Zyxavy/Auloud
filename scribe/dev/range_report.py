"""Reduce bench_range.py workspaces to numeric results without copying logs or text."""

import argparse
import csv
import hashlib
import json
from collections import defaultdict
from pathlib import Path
from statistics import median


def coverage(intervals):
    """Elapsed seconds with at least one active interval."""
    total = right = 0
    for start, end in sorted(intervals):
        total += max(0, end - max(start, right))
        right = max(right, end)
    return total


def stages(rows):
    intervals = defaultdict(list)
    queued = {}
    callbacks = defaultdict(list)
    for row in sorted(rows, key=lambda r: r["start"]):
        start, end = row["start"], row["end"]
        name = row["name"]
        if name == "queued":
            queued[row["pid"], row["chapter"]] = start
        elif name == "started":
            intervals["queue"].append((queued.pop((row["pid"], row["chapter"])), start))
        elif name == "sentence":
            callbacks[row["pid"], row["thread"], row["chapter"]].append((start, end))
        elif name != "assembly" and end > start:
            intervals[name].append((start, end))

    for row in rows:
        if row["name"] == "assembly":
            left = row["start"]
            for start, end in callbacks[row["pid"], row["thread"], row["chapter"]]:
                intervals["assembly"].append((left, start))
                left = end
            intervals["assembly"].append((left, row["end"]))
    return {
        key: [round(coverage(parts), 5), round(sum(b - a for a, b in parts), 5)]
        for key, parts in sorted(intervals.items())
    }


def summarize(result, rows, samples):
    t = result["times"]
    start, end = t["start"], t["end"]
    rows = [r for r in rows if start <= r["start"] <= r["end"] <= end]
    completed = [r for r in rows if r["name"] == "validated"]
    final = [r for r in completed if r["start"] >= t.get("resume", start)]
    (counts,) = [r for r in rows if r["name"] == "counts"]
    selected = result["selected"]
    if (
        not result["valid"]
        or counts["omitted"]
        or sorted(r["chapter"] for r in final) != selected
        or sum(r["audio_ms"] for r in final) != result["audio_ms"]
    ):
        raise ValueError("Export and validated chapters disagree")
    reused = sorted(r["chapter"] for r in final if r["reused"])
    rebuilt = sorted(r["chapter"] for r in final if not r["reused"])
    case = result["case"]
    expected = {
        "cold": [],
        "warm": selected,
        "overlap": list(range(211, 221)),
        "edit": list(range(211, 215)) + list(range(216, 231)),
    }
    if case in expected and reused != expected[case]:
        raise ValueError(f"Unexpected {case} reuse: {reused}")
    if case == "pause" and "dispatched" in result:
        # Resume can assemble a chapter entirely from speech cached before Pause.
        dispatched = result["dispatched"]
        resumed_frames = sum(r["name"] == "frame" and r["start"] >= t["resume"] for r in rows)
        if (
            dispatched != sorted(set(dispatched).intersection(rebuilt))
            or len(dispatched) != resumed_frames
        ):
            raise ValueError("Unexpected resumed chapter dispatch")
    elif "dispatched" in result and result["dispatched"] != rebuilt:
        raise ValueError("Dispatched chapters differ from rebuilt chapters")
    if any(r["chapter"] not in selected for r in rows if "chapter" in r):
        raise ValueError("Work outside the selection")
    if case == "edit" and counts["misses"] != 1:
        raise ValueError("The edit must synthesize exactly one sentence")
    if case in ("cold", "overlap") and not counts["misses"]:
        raise ValueError("New chapters did no synthesis")
    if counts["hits"] + counts["misses"] != 26 * len(rebuilt):
        raise ValueError("Sentence count does not match the benchmark fixture")
    backend = result["backend"]
    engine = "rust" if result["device"] == "auto" else "python"
    if backend["engine"] != engine:
        raise ValueError("Unexpected backend")
    memory = [(ram, gpu) for timestamp, ram, gpu in samples if start <= timestamp <= end]
    if not memory or samples[0][0] > start or samples[-1][0] < t["export"]:
        raise ValueError("Memory samples do not cover rendering")
    elapsed = end - start
    metrics = dict(
        first_s=round(min(r["end"] for r in completed) - start, 4),
        wall_s=round(elapsed, 4),
        validate_s=round(end - t["export"], 4),
        selected_x=round(result["audio_ms"] / 1000 / elapsed, 3),
        audio_ms=result["audio_ms"],
        hits=counts["hits"],
        misses=counts["misses"],
        synth_calls=sum(r["name"] == "synthesis" for r in rows),
        ram_mib=round(max(ram for ram, _ in memory) / 2**20),
        vram_mib=max((gpu for _, gpu in memory if gpu is not None), default=None),
        samples=len(memory),
        frame_workers=len({r["pid"] for r in rows if r["name"] == "frame"}),
        stages=stages(rows),
        selected=selected,
        rebuilt=rebuilt,
        reused=reused,
        engine=engine,
        workers=backend["workers"],
        threads=backend["threads"],
        script_sha256=result["script_sha256"],
        valid=True,
    )
    if case == "pause":
        metrics.update(
            pause_s=round(t["paused"] - t["pause"], 4),
            prior_calls=sum(r["name"] == "synthesis" and r["end"] < t["resume"] for r in rows),
            resume_s=round(end - t["resume"], 4),
        )
    if "bundle_id" in result:
        metrics["bundle_id"] = result["bundle_id"]
    if "requests" in result:
        metrics["requests"] = result["requests"]
        if result["requests"] != counts["misses"]:
            raise ValueError("Dispatched requests differ from synthesis misses")
    if "text_timing_sha256" in result:
        metrics["text_timing_sha256"] = result["text_timing_sha256"]
    frames = [r for r in rows if r["name"] == "frame"]
    ready = sorted(r["chapter"] for r in rows if r["name"] == "chapter_ready")
    if "peak_rms_dbfs" in result:
        metrics["peak_rms_dbfs"] = result["peak_rms_dbfs"]
        metrics["ready"] = ready
        first = next(r["end"] for r in final if r["chapter"] == selected[0])
        last_synthesis = max(r["end"] for r in rows if r["name"] == "synthesis")
        metrics["first_selected_s"] = round(first - start, 4)
        metrics["synthesis_after_first_s"] = round(last_synthesis - first, 4)
    if engine == "rust" and case != "pause" and len(frames) != len(rebuilt):
        raise ValueError("Expected exactly one worker frame per rebuilt fixture chapter")
    if frames and case != "pause":
        window = max(r["end"] for r in frames) - min(r["start"] for r in frames)
        busy = sum(r["end"] - r["start"] for r in frames)
        workers = min(backend["workers"], len(frames)) if ready else backend["workers"]
        metrics["idle_worker_s"] = round(window * workers - busy, 5)
    if rebuilt:
        first_new = min(r["end"] for r in final if not r["reused"])
        metrics["first_rebuilt_s"] = round(first_new - start, 4)
    return metrics


def report(root):
    grouped = defaultdict(list)
    reference = {}
    metadata = json.loads((root / "input.json").read_bytes())
    expected = metadata.pop("expected")
    if not expected or any(not (root / path).is_file() for path in expected):
        raise ValueError("Incomplete benchmark matrix")
    script = next((root / ".scribe").glob("*/script.json"))
    chapters = json.loads(script.read_bytes())["chapters"]
    canonical = json.dumps(chapters, sort_keys=True, separators=(",", ":")).encode()
    metadata["chapters_sha256"] = hashlib.sha256(canonical).hexdigest()
    models = next(root.glob("*-*-*/models"))
    metadata["models"] = {}
    for model in sorted(models.iterdir()):
        with model.open("rb") as f:
            metadata["models"][model.name] = hashlib.file_digest(f, "sha256").hexdigest()
    for relative in expected:
        path = root / relative
        trial, device, size = path.parent.name.split("-")
        result = json.loads(path.read_bytes())
        rows = []
        for trace in (path.parent / "trace").glob("*.jsonl"):
            rows.extend(
                dict(json.loads(line), pid=trace.stem) for line in trace.read_bytes().splitlines()
            )
        with (path.parent / "samples.csv").open() as f:
            samples = [
                (int(t) / int(freq), int(ram), int(gpu) if gpu else None)
                for t, freq, ram, gpu in csv.reader(f)
                if ram or int(t) / int(freq) <= result["times"]["end"]
            ]
        metrics = summarize(result, rows, samples)
        job = path.parent / "jobs" / result["job"]
        log = (job / "build.log").read_bytes().replace(b"\x00", b"")
        if device == "auto":
            ready = [line for line in log.splitlines() if b" ready (" in line]
            if b"continuing on CPU" in log or any(
                b"CUDAExecutionProvider" not in line for line in ready
            ):
                raise ValueError("CUDA unavailable")
            if result["case"] == "warm":
                if ready or metrics["frame_workers"] or metrics["synth_calls"]:
                    raise ValueError("Warm build launched synthesis workers")
            required = min(metrics["workers"], len(metrics["rebuilt"]))
            if required and (len(ready) < required or not metrics["frame_workers"]):
                raise ValueError("Missing CUDA worker evidence")
        state = json.loads((job / "job.json").read_bytes())
        ids = metrics["selected"]
        selection = str(ids[0]) if len(ids) == 1 else f"{ids[0]}-{ids[-1]}"
        if (
            state["state"] != "done"
            or state["exit"] != 0
            or state["chapters"] != selection
            or state["device"] != device
            or result["device"] != device
        ):
            raise ValueError("Unexpected desktop job status or selection")
        summary = state["summary"]
        if (summary["audio_ms"], summary["cached"], summary["rendered"]) != (
            metrics["audio_ms"],
            metrics["hits"],
            metrics["misses"],
        ):
            raise ValueError("Desktop summary and trace counters disagree")
        metrics["trial"] = int(trial)
        key = f"{device}-{size}" if size == "pause" else f"{device}-{size}-{result['case']}"
        pipeline = metadata.get("pipeline", {}).get(trial)
        mode = pipeline or metadata.get("dispatch", {}).get(trial)
        if mode:
            if pipeline:
                expected_ready = metrics["rebuilt"] if pipeline == "overlap" else []
                if metrics["ready"] != expected_ready:
                    raise ValueError("Unexpected chapter readiness signals")
            if "boundaries_ms" in result:
                script, boundaries = reference.setdefault(
                    key, (result["script_sha256"], result["boundaries_ms"])
                )
                if result["script_sha256"] != script:
                    raise ValueError("Different scripts in benchmark comparison")
                metrics["max_boundary_delta_ms"] = max(
                    abs(a - b) for a, b in zip(boundaries, result["boundaries_ms"], strict=True)
                )
            dispatch = "fixed" if pipeline else mode
            if metrics["rebuilt"] and f"dispatch={dispatch}".encode() not in log:
                raise ValueError("Missing dispatch evidence")
            if (metrics["workers"], metrics["threads"]) != (2, 4):
                raise ValueError("Unexpected GPU worker layout")
            key = f"{mode}-{key}"
        grouped[key].append(metrics)
    for name, runs in grouped.items():
        print(name, len(runs), end=" ")
        for field in [
            "first_s",
            "wall_s",
            "selected_x",
            "ram_mib",
            "vram_mib",
            "idle_worker_s",
            "max_boundary_delta_ms",
            "first_selected_s",
            "synthesis_after_first_s",
        ]:
            values = [r[field] for r in runs if r.get(field) is not None]
            if values:
                bounds = f"[{min(values):.2f}, {max(values):.2f}]"
                print(f"{field} {median(values):.2f} {bounds}", end=" ")
        print()
    return dict(input=metadata, runs=grouped)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    args = parser.parse_args()
    data = report(args.root)
    with (args.root / "report.jsonl").open("w", encoding="utf-8") as output:
        print(json.dumps({"input": data["input"]}), file=output)
        for case, runs in data["runs"].items():
            for run in runs:
                print(json.dumps(dict(case=case, **run)), file=output)
