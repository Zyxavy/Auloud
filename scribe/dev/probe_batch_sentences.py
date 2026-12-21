"""Throwaway probe (RT5 spike 1): do multi-sentence Kokoro calls keep per-sentence audio?

Run from scribe/::

    uv run --no-sync python dev/probe_batch_sentences.py <work_dir>

Driver: each case runs in its own child process (clean VRAM peaks), then it
prints the table and the quality numbers and writes 3 R/G8 WAV pairs to a temp
folder. Cases: R = today's per-sentence engine.synth; G<k> = up to k
consecutive sentences per _infer call (token cap 500), with each sentence cut
at the model's phoneme edges and post-processed the way Kokoro.create_timed
post-processes one sentence (trim, then pause insertion). Reads script.json and
cast.yaml only; touches no cache, bundle or work-dir file.
"""

from __future__ import annotations

import argparse
import json
import os
import queue
import random
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import probe_render_levers as base  # noqa: E402  (loaders, engine build, GPU sampler)

from kokoro_onnx.pauses import insert as insert_pauses  # noqa: E402
from kokoro_onnx.sliding import timings, token_edges  # noqa: E402
from kokoro_onnx.trim import trim as trim_audio  # noqa: E402

SR = base.SAMPLE_RATE
LANG = "en-us"  # same as KokoroEngine
SENTENCE_PAUSE, CLAUSE_PAUSE = 0.25, 0.10  # Kokoro.create_timed defaults
TOKEN_CAP = 500  # model context 510 including the 2 pad tokens
CASE_TIMEOUT_S = 600
CASES = {
    "R_t1": ("R", 1, 1),
    "R_t8": ("R", 1, 8),
    "G2_t1": ("G", 2, 1),
    "G2_t8": ("G", 2, 8),
    "G4_t1": ("G", 4, 1),
    "G4_t8": ("G", 4, 8),
    "G8_t1": ("G", 8, 1),
    "G8_t8": ("G", 8, 8),
}


def phonemes_of(kok, text: str) -> str:
    return " ".join(kok.tokenizer.phonemize(text, LANG).split())


def make_groups(kok, phon: list[str], k: int) -> list[list[int]]:
    """Greedy runs of consecutive sentences: at most k, and at most TOKEN_CAP tokens."""
    for i, p in enumerate(phon):
        if not p or len(kok.tokenizer.tokenize(p, limit=None)) > TOKEN_CAP:
            raise ValueError(f"sentence {i} is empty or over the token cap")
    groups: list[list[int]] = []
    cur: list[int] = []
    for i in range(len(phon)):
        cand = cur + [i]
        n = len(kok.tokenizer.tokenize(" ".join(phon[j] for j in cand), limit=None))
        if cur and (len(cand) > k or n > TOKEN_CAP):
            groups.append(cur)
            cur = [i]
        else:
            cur = cand
    if cur:
        groups.append(cur)
    return groups


def group_synth(kok, texts: list[str], voice: str) -> list[np.ndarray]:
    """One _infer over the joined sentences; one post-processed slice per sentence."""
    phon = [phonemes_of(kok, t) for t in texts]  # timed: phonemizing is part of the cost
    joined = " ".join(phon)
    tokens = kok.tokenizer.tokenize(joined, limit=None)
    # Library convention: the style row is chosen by this call's token count
    style = kok._style_for(kok.get_voice_style(voice), len(tokens))
    audio, duration = kok._infer(tokens, style, 1.0)
    edges = token_edges(duration, len(audio))[1:]  # edges[k] = start of token k
    starts, pos = [], 0
    for p in phon:
        starts.append(len(kok.tokenizer.known(joined[:pos])))  # first token of each sentence
        pos += len(p) + 1
    bounds = [0] + [int(edges[s]) for s in starts[1:]] + [len(audio)]
    out: list[np.ndarray] = []
    for i, p in enumerate(phon):
        raw = audio[bounds[i] : bounds[i + 1]]
        if raw.size == 0:
            out.append(raw)
            continue
        known = kok.tokenizer.known(p)
        trimmed, (head, _) = trim_audio(raw)
        local = np.clip(
            edges[starts[i] : starts[i] + len(known) + 1] - bounds[i] - head, 0, len(trimmed)
        )
        if len(trimmed) == 0:
            out.append(trimmed)
            continue
        piece, _ = insert_pauses(
            trimmed, timings(known, local, SR), SR, SENTENCE_PAUSE, CLAUSE_PAUSE
        )
        out.append(piece.astype(np.float32, copy=False))
    return out


def run_jobs(jobs, threads: int):
    """Run zero-argument jobs on a thread pool; returns wall, results and per-job seconds."""
    pending: queue.Queue[int] = queue.Queue()
    for i in range(len(jobs)):
        pending.put(i)
    results: list = [None] * len(jobs)
    took = [0.0] * len(jobs)
    errors: list[str] = []

    def worker() -> None:
        while True:
            try:
                i = pending.get_nowait()
            except queue.Empty:
                return
            t0 = time.perf_counter()
            try:
                results[i] = jobs[i]()
            except Exception as exc:  # recorded, re-raised below
                errors.append(repr(exc))
                return
            took[i] = time.perf_counter() - t0

    pool = [threading.Thread(target=worker) for _ in range(threads)]
    t0 = time.perf_counter()
    for t in pool:
        t.start()
    for t in pool:
        t.join()
    wall = time.perf_counter() - t0
    if errors:
        raise RuntimeError("; ".join(errors[:3]))
    return wall, results, took


def child(work: Path, key: str, out: Path) -> None:
    from device import ensure_cuda_dlls

    ensure_cuda_dlls()
    mode, k, threads = CASES[key]
    texts = base.load_sentences(work)
    voice = base.narrator_voice(work)
    sampler = base.GpuSampler()
    base_mem = base.read_gpu()
    sampler.start()
    try:
        engine, active = base.build_engine(base.FP32)
        kok = engine._kokoro
        for text in texts[:2]:
            engine.synth(text, voice, 1.0)  # warm-up, untimed
        phon = [phonemes_of(kok, t) for t in texts]
        groups = [[i] for i in range(len(texts))] if mode == "R" else make_groups(kok, phon, k)
        calls = [0]
        lock = threading.Lock()
        orig_infer = kok._infer

        def counting(*args, **kwargs):
            with lock:
                calls[0] += 1
            return orig_infer(*args, **kwargs)

        kok._infer = counting  # instance attribute: the library calls self._infer
        if mode == "R":
            jobs = [lambda i=g[0]: [engine.synth(texts[i], voice, 1.0)] for g in groups]
        else:
            jobs = [lambda g=g: group_synth(kok, [texts[i] for i in g], voice) for g in groups]
        sampler.timed = True
        wall, results, took = run_jobs(jobs, threads)
        sampler.timed = False
    finally:
        sampler.stop()

    audio: list = [None] * len(texts)
    ms = [0.0] * len(texts)
    for g, res, t in zip(groups, results, took):
        for pos, i in enumerate(g):
            audio[i] = res[pos]
            ms[i] = 1000 * t  # a sentence waits for its whole call
    call_ms = [1000 * t for t in took]
    util, _, _ = base.gpu_summary(sampler.samples)
    result = {
        "key": key,
        "mode": mode,
        "group_cap": k,
        "threads": threads,
        "providers": active,
        "sentences": len(texts),
        "jobs": len(groups),
        "group_sizes": [len(g) for g in groups],
        "group_tokens": [
            len(kok.tokenizer.tokenize(" ".join(phon[i] for i in g), limit=None)) for g in groups
        ],
        "wall_s": wall,
        "sent_per_s": len(texts) / wall,
        "infer_calls": calls[0],
        "call_ms_mean": base.mean(call_ms),
        "call_ms_p95": float(np.percentile(call_ms, 95)),
        "sent_ms_mean": base.mean(ms),
        "sent_ms_p95": float(np.percentile(ms, 95)),
        "audio_s": sum(len(a) for a in audio) / SR,
        "util_mean": util,
        "vram_base_mb": base_mem[1] if base_mem else None,
        "vram_peak_mb": sampler.samples and max(m for _, _, m in sampler.samples),
    }
    np.savez(out / f"{key}.npz", **{f"arr_{i}": a for i, a in enumerate(audio)})
    (out / f"case_{key}.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
    print(json.dumps(result))


def run_child(key: str, work: Path, out: Path) -> dict:
    log = out / f"log_{key}.txt"
    cmd = [
        sys.executable,
        str(Path(__file__).resolve()),
        str(work),
        "--case",
        key,
        "--out",
        str(out),
    ]
    t0 = time.perf_counter()
    try:
        with open(log, "w", encoding="utf-8") as fh:
            proc = subprocess.run(
                cmd,
                stdout=fh,
                stderr=subprocess.STDOUT,
                timeout=CASE_TIMEOUT_S,
                env={**os.environ, "PYTHONUTF8": "1"},
                cwd=str(base.ROOT),
            )
    except subprocess.TimeoutExpired:
        return {"status": f"TIMEOUT after {CASE_TIMEOUT_S} s"}
    elapsed = time.perf_counter() - t0
    result_file = out / f"case_{key}.json"
    if proc.returncode != 0 or not result_file.exists():
        tail = log.read_text(encoding="utf-8", errors="replace").splitlines()[-8:]
        return {"status": f"ERROR rc={proc.returncode}", "tail": tail, "elapsed_s": elapsed}
    result = json.loads(result_file.read_text(encoding="utf-8"))
    result.update(status="OK", elapsed_s=elapsed)
    return result


def rms(x: np.ndarray) -> float:
    return float(np.sqrt(np.mean(np.square(x)))) if len(x) else 0.0


def envelope(x: np.ndarray, frame: int = 1200) -> np.ndarray:  # 50 ms RMS frames at 24 kHz
    n = len(x) // frame
    return np.sqrt((x[: n * frame].reshape(n, frame) ** 2).mean(1)) if n else np.array([])


def pearson(x: np.ndarray, y: np.ndarray) -> float:
    m = min(len(x), len(y))
    if m < 2:
        return float("nan")
    x, y = x[:m], y[:m]
    if x.std() == 0 or y.std() == 0:
        return float("nan")
    return float(np.corrcoef(x, y)[0, 1])


def compare(ref, test, n: int) -> list[dict]:
    rows = []
    for i in range(n):
        a = ref[f"arr_{i}"].astype(np.float64)
        b = test[f"arr_{i}"].astype(np.float64)
        rows.append(
            {
                "i": i,
                "ref_len": len(a),
                "test_len": len(b),
                "ratio": len(b) / len(a) if len(a) else float("nan"),
                "ref_first": rms(a[:480]),
                "ref_last": rms(a[-480:]),
                "test_first": rms(b[:480]),
                "test_last": rms(b[-480:]),
                "corr": pearson(envelope(a), envelope(b)),
                "flag": "EMPTY" if len(b) == 0 else ("UNDER50" if len(b) < 0.5 * len(a) else ""),
            }
        )
    return rows


def summarize(rows: list[dict], ref_len_total: int, test_len_total: int) -> dict:
    ratios = np.array([r["ratio"] for r in rows if r["ratio"] == r["ratio"]])
    corrs = np.array([r["corr"] for r in rows if r["corr"] == r["corr"]])
    worst = sorted(rows, key=lambda r: r["corr"] if r["corr"] == r["corr"] else -2.0)[:3]
    return {
        "ratio_mean": float(ratios.mean()),
        "ratio_min": float(ratios.min()),
        "ratio_max": float(ratios.max()),
        "ratio_outside_0.85_1.15": int(((ratios < 0.85) | (ratios > 1.15)).sum()),
        "corr_mean": float(corrs.mean()),
        "corr_median": float(np.median(corrs)),
        "corr_min": float(corrs.min()),
        "corr_nan": len(rows) - len(corrs),
        "worst_corr": [(r["i"], round(r["corr"], 4)) for r in worst],
        "flags": [(r["i"], r["flag"]) for r in rows if r["flag"]],
        "edge_rms_test_max": float(max(max(r["test_first"], r["test_last"]) for r in rows)),
        "edge_rms_ref_max": float(max(max(r["ref_first"], r["ref_last"]) for r in rows)),
        "edge_rms_test_mean": float(
            np.mean([(r["test_first"] + r["test_last"]) / 2 for r in rows])
        ),
        "edge_rms_ref_mean": float(np.mean([(r["ref_first"] + r["ref_last"]) / 2 for r in rows])),
        "total_len_ratio": test_len_total / ref_len_total,
        "total_s_test": test_len_total / SR,
        "total_s_ref": ref_len_total / SR,
    }


def driver(work: Path) -> None:
    out = Path(tempfile.mkdtemp(prefix="auloud_batch_probe_"))
    texts = base.load_sentences(work)
    voice = base.narrator_voice(work)
    print(f"out: {out}")
    print(f"voice {voice}, {len(texts)} sentences, {sum(map(len, texts))} chars", flush=True)
    results: dict[str, dict] = {}
    for key in CASES:
        results[key] = run_child(key, work, out)
        print(
            f"{key}: {results[key]['status']} ({results[key].get('elapsed_s', 0):.0f} s)",
            flush=True,
        )
    print()
    head = (
        f"{'case':<7}{'status':<9}{'jobs':>5}{'infer':>6}{'wall_s':>8}{'sent/s':>8}"
        f"{'call_ms':>9}{'call_p95':>9}{'GPU%':>7}{'VRAM_MB':>9}  groups"
    )
    print(head)
    print("-" * len(head))
    for key, r in results.items():
        if r["status"] != "OK":
            print(f"{key:<7}{r['status']}")
            continue
        sizes = r["group_sizes"]
        print(
            f"{key:<7}{'OK':<9}{r['jobs']:>5}{r['infer_calls']:>6}{r['wall_s']:>8.1f}{r['sent_per_s']:>8.3f}"
            f"{r['call_ms_mean']:>9.0f}{r['call_ms_p95']:>9.0f}"
            f"{(r['util_mean'] or 0):>7.1f}{r['vram_peak_mb']:>9.0f}"
            f"  {min(sizes)}-{max(sizes)} sent/call, {sum(sizes)} sent"
        )
    quality = {}
    if results["R_t1"]["status"] == "OK":
        ref = np.load(out / "R_t1.npz")
        ref_total = sum(len(ref[f"arr_{i}"]) for i in range(len(texts)))
        for key in CASES:
            if key == "R_t1" or results[key]["status"] != "OK":
                continue
            test = np.load(out / f"{key}.npz")
            rows = compare(ref, test, len(texts))
            test_total = sum(len(test[f"arr_{i}"]) for i in range(len(texts)))
            quality[key] = {"summary": summarize(rows, ref_total, test_total), "rows": rows}
        # Determinism: same path at 1 and 8 threads should be identical audio
        for key in ("R_t8", "G8_t8"):
            if results[key]["status"] == "OK":
                base_key = key.replace("_t8", "_t1")
                a = np.load(out / f"{base_key}.npz")
                b = np.load(out / f"{key}.npz")
                same = all(
                    len(a[f"arr_{i}"]) == len(b[f"arr_{i}"])
                    and np.array_equal(a[f"arr_{i}"], b[f"arr_{i}"])
                    for i in range(len(texts))
                )
                print(f"determinism {key} vs {base_key}: identical audio = {same}")
    print()
    for key, q in quality.items():
        s = q["summary"]
        print(
            f"{key} vs R_t1: ratio mean {s['ratio_mean']:.3f} "
            f"min {s['ratio_min']:.3f} max {s['ratio_max']:.3f}, "
            f"outside 0.85-1.15: {s['ratio_outside_0.85_1.15']}, corr "
            f"mean {s['corr_mean']:.3f} median {s['corr_median']:.3f} "
            f"min {s['corr_min']:.3f} nan {s['corr_nan']}, edge RMS max test "
            f"{s['edge_rms_test_max']:.4f} ref {s['edge_rms_ref_max']:.4f}, "
            f"total len ratio {s['total_len_ratio']:.4f} ("
            f"{s['total_s_test']:.1f} s vs {s['total_s_ref']:.1f} s), "
            f"worst {s['worst_corr']}, flags {s['flags']}"
        )
    wav_dir = Path(tempfile.mkdtemp(prefix="auloud_batch_wav_"))
    if "G8_t1" in quality:
        rows = quality["G8_t1"]["rows"]
        worst = sorted(rows, key=lambda r: r["corr"] if r["corr"] == r["corr"] else -2.0)[:3]
        rest = [r["i"] for r in rows if r not in worst]
        picks = [r["i"] for r in worst] + random.Random(1).sample(rest, 3)
        test = np.load(out / "G8_t1.npz")
        for i in picks:
            base.write_wav(wav_dir / f"s{i:02d}_R.wav", ref[f"arr_{i}"])
            base.write_wav(wav_dir / f"s{i:02d}_G8.wav", test[f"arr_{i}"])
        print(f"WAV pairs (R then G8), worst 3 first then 3 random: {wav_dir}  sentences {picks}")
    (out / "summary.json").write_text(
        json.dumps(
            {"results": results, "quality": {k: v["summary"] for k, v in quality.items()}},
            indent=2,
            default=str,
        ),
        encoding="utf-8",
    )
    print(f"summary: {out / 'summary.json'}")


def main() -> None:
    ap = argparse.ArgumentParser(
        description="RT5 spike 1: multi-sentence Kokoro calls (throwaway)."
    )
    ap.add_argument("work_dir", type=Path)
    ap.add_argument("--case", choices=sorted(CASES))
    ap.add_argument("--out", type=Path)
    args = ap.parse_args()
    if args.case:
        child(args.work_dir, args.case, args.out)
    else:
        driver(args.work_dir)


if __name__ == "__main__":
    main()
