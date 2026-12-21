"""Throwaway probe (RT5 spike 2): one process with 8 threads vs several processes.

Run from scribe/::

    uv run --no-sync python dev/probe_proc_vs_thread.py <work_dir>

Every config runs the per-sentence engine.synth path (fp32, CUDA) on the same
40 sentences. P<p>T<t>: p worker processes (spawn), each with its own ONNX
session and t threads, the sentences split evenly. Workers warm up, then wait
on a barrier, so they start together. Aggregate sentences/s = 40 / (latest
finish - earliest start). P4T2 runs only if P2T4 peak total VRAM is under 4.5 GB.
Reads script.json and cast.yaml only; touches no cache, bundle or work-dir file.
"""

from __future__ import annotations

import argparse
import json
import multiprocessing as mp
import queue
import sys
import tempfile
import threading
import time
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import probe_render_levers as base  # noqa: E402  (loaders, engine build, GPU sampler)

CASE_TIMEOUT_S = 600
VRAM_GATE_MB = 4500


def worker(name: str, texts: list[str], voice: str, threads: int, barrier, q) -> None:
    try:
        from device import ensure_cuda_dlls

        ensure_cuda_dlls()
        engine, active = base.build_engine(base.FP32)
        for text in texts[:2]:
            engine.synth(text, voice, 1.0)  # warm-up, untimed
        barrier.wait(timeout=CASE_TIMEOUT_S)
        t0 = time.time()
        wall, _, ms = base.run_timed([engine], [threads], texts, voice)
        t1 = time.time()
        q.put(
            {
                "name": name,
                "n": len(texts),
                "t0": t0,
                "t1": t1,
                "wall_s": wall,
                "ms_mean": base.mean(ms),
                "ms_p95": float(np.percentile(ms, 95)),
                "providers": active,
            }
        )
    except Exception as exc:
        try:
            barrier.abort()
        except Exception:
            pass
        q.put({"name": name, "error": repr(exc)})


def run_config(texts: list[str], voice: str, procs: int, threads: int) -> dict:
    label = f"P{procs}T{threads}"
    ctx = mp.get_context("spawn")
    barrier = ctx.Barrier(procs + 1)  # the workers plus this process
    q = ctx.Queue()
    size = len(texts) // procs
    chunks = [texts[i * size : (i + 1) * size] for i in range(procs)]
    base_mem = base.read_gpu()
    sampler = base.GpuSampler()
    sampler.start()
    ps = [
        ctx.Process(target=worker, args=(f"w{i}", chunk, voice, threads, barrier, q))
        for i, chunk in enumerate(chunks)
    ]
    for p in ps:
        p.start()
    status, results = "OK", []
    try:
        barrier.wait(timeout=CASE_TIMEOUT_S)
        sampler.timed = True
        deadline = time.time() + CASE_TIMEOUT_S
        for _ in ps:
            results.append(q.get(timeout=max(1.0, deadline - time.time())))
        sampler.timed = False
    except (queue.Empty, threading.BrokenBarrierError):
        status = f"TIMEOUT or broken barrier after {CASE_TIMEOUT_S} s"
    finally:
        sampler.timed = False
        sampler.stop()
        for p in ps:
            p.join(timeout=30)
            if p.is_alive():
                p.terminate()
    errors = [r["error"] for r in results if "error" in r]
    if errors:
        status = "ERROR " + "; ".join(errors[:2])
    out = {
        "config": label,
        "procs": procs,
        "threads": threads,
        "status": status,
        "vram_base_mb": base_mem[1] if base_mem else None,
    }
    if status != "OK":
        return out
    start = min(r["t0"] for r in results)
    end = max(r["t1"] for r in results)
    util, peak, _ = base.gpu_summary(sampler.samples)
    out.update(
        sentences=sum(r["n"] for r in results),
        window_s=end - start,
        sent_per_s=sum(r["n"] for r in results) / (end - start),
        gpu_util_mean=util,
        vram_peak_mb=peak,
        providers=results[0]["providers"],
        per_proc=[
            {
                "name": r["name"],
                "n": r["n"],
                "start_rel_s": r["t0"] - start,
                "end_rel_s": r["t1"] - start,
                "wall_s": r["wall_s"],
                "sent_per_s": r["n"] / r["wall_s"],
                "ms_mean": r["ms_mean"],
                "ms_p95": r["ms_p95"],
            }
            for r in sorted(results, key=lambda r: r["name"])
        ],
    )
    return out


def verdict(ratio: float) -> str:
    if ratio > 1.3:
        return "rule: P2T4 > 1.3x P1T8, so in-process contention (GIL/host) is the limiter"
    if abs(ratio - 1.0) <= 0.10:
        return "rule: P2T4 within 10% of P1T8, so the device/driver is the limiter"
    return (
        "rule: neither branch applies (ratio between "
        "0.9 and 1.3 outside the 10% band, or below 0.9)"
    )


def main() -> None:
    ap = argparse.ArgumentParser(description="RT5 spike 2: processes vs threads (throwaway).")
    ap.add_argument("work_dir", type=Path)
    args = ap.parse_args()
    texts = base.load_sentences(args.work_dir)
    voice = base.narrator_voice(args.work_dir)
    print(f"voice {voice}, {len(texts)} sentences, {sum(map(len, texts))} chars", flush=True)
    results: dict[str, dict] = {}
    for procs, threads in ((1, 8), (2, 4)):
        results[f"P{procs}T{threads}"] = run_config(texts, voice, procs, threads)
        r = results[f"P{procs}T{threads}"]
        print(f"{r['config']}: {r['status']} {r.get('sent_per_s', 0):.3f} sent/s", flush=True)
    p2 = results["P2T4"]
    if p2["status"] == "OK" and p2["vram_peak_mb"] < VRAM_GATE_MB:
        results["P4T2"] = run_config(texts, voice, 4, 2)
        r = results["P4T2"]
        print(f"P4T2: {r['status']} {r.get('sent_per_s', 0):.3f} sent/s", flush=True)
    else:
        results["P4T2"] = {
            "config": "P4T2",
            "status": f"SKIPPED: P2T4 peak {p2.get('vram_peak_mb')} MB not under {VRAM_GATE_MB} MB",
        }
        print(f"P4T2: {results['P4T2']['status']}", flush=True)
    print()
    head = (
        f"{'config':<8}{'status':<10}{'sent/s':>8}{'window_s':>10}{'GPU%':>7}"
        f"{'VRAM_peak':>11}{'VRAM_base':>11}  per-process (start..end s, sent/s)"
    )
    print(head)
    print("-" * len(head))
    for label, r in results.items():
        if r["status"] != "OK":
            print(f"{label:<8}{r['status']}")
            continue
        procs = " | ".join(
            f"{p['start_rel_s']:.1f}..{p['end_rel_s']:.1f} {p['sent_per_s']:.2f}"
            for p in r["per_proc"]
        )
        print(
            f"{label:<8}{'OK':<10}{r['sent_per_s']:>8.3f}"
            f"{r['window_s']:>10.1f}{(r['gpu_util_mean'] or 0):>7.1f}"
            f"{r['vram_peak_mb']:>11.0f}{(r['vram_base_mb'] or 0):>11.0f}  {procs}"
        )
    p1 = results["P1T8"]
    if p1["status"] == "OK" and p2["status"] == "OK":
        ratio = p2["sent_per_s"] / p1["sent_per_s"]
        print(f"\nP2T4 / P1T8 = {ratio:.3f}; {verdict(ratio)}")
    out = Path(tempfile.mkdtemp(prefix="auloud_proc_thread_"))
    (out / "summary.json").write_text(json.dumps(results, indent=2, default=str), encoding="utf-8")
    print(f"summary: {out / 'summary.json'}")


if __name__ == "__main__":
    main()
