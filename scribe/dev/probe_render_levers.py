"""Throwaway probe (render levers): what speeds up Kokoro synthesis on the RTX 4050?

Run from scribe/::

    uv run --no-sync python dev/probe_render_levers.py <work_dir>

Without --case this is the driver: each case runs in its own child process
(clean VRAM peaks), then it prints the table, the fp16 quality numbers, and
writes 3 fp32/fp16 WAV pairs to a temp folder. Reads script.json and cast.yaml
from the work dir only; touches no cache, bundle or work-dir file.
"""

from __future__ import annotations

import argparse
import importlib.metadata
import json
import os
import queue
import re
import subprocess
import sys
import tempfile
import threading
import time
import wave
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

MODELS = ROOT / "models"
FP32 = MODELS / "kokoro-v1.0.onnx"
FP16 = MODELS / "kokoro-v1.0-fp16.onnx"
VOICES = MODELS / "voices-v1.0.bin"
PROVIDERS = ["CUDAExecutionProvider", "CPUExecutionProvider"]
SAMPLE_RATE = 24000
SENTENCE_COUNT = 40
MIN_CHARS = 20
FIRST_CHAPTER = 97
CASE_TIMEOUT_S = 600
VRAM_CAP_MB = 5500
GPU_QUERY = [
    "nvidia-smi",
    "--query-gpu=utilization.gpu,memory.used",
    "--format=csv,noheader,nounits",
]

# case -> (model, threads per session); one entry per session.
CASES = {
    "A1": (FP32, [1]),
    "C": (FP32, [1]),
    "A8": (FP32, [8]),
    "B2": (FP32, [4, 4]),
    "B3": (FP32, [3, 3, 2]),
    "D1": (FP16, [1]),
    "D8": (FP16, [8]),
}


def mean(xs) -> float:
    return float(np.mean(xs)) if len(xs) else float("nan")


def narrator_voice(work: Path) -> str:
    text = (work / "cast.yaml").read_text(encoding="utf-8")
    match = re.search(r"^narrator:[ \t]*\n(?:[ \t]+.*\n)*?[ \t]+voice:[ \t]*(\S+)", text, re.M)
    if not match:
        raise SystemExit("no narrator voice in cast.yaml")
    return match.group(1)


def load_sentences(work: Path) -> list[str]:
    script = json.loads((work / "script.json").read_text(encoding="utf-8"))
    chapters = script["chapters"] if isinstance(script, dict) else script
    picked: list[str] = []
    for chapter in chapters:
        if (chapter.get("chapter") or 0) < FIRST_CHAPTER:
            continue
        for block in chapter.get("blocks", []):
            for sentence in block.get("sentences", []):
                text = (sentence.get("text") or "").strip()
                if len(text) >= MIN_CHARS:
                    picked.append(text)
        if len(picked) >= SENTENCE_COUNT:
            break
    if len(picked) < SENTENCE_COUNT:
        raise SystemExit(f"only {len(picked)} usable sentences from chapter {FIRST_CHAPTER}")
    return picked[:SENTENCE_COUNT]


def read_gpu():
    try:
        out = subprocess.run(
            GPU_QUERY, capture_output=True, text=True, timeout=15, check=True
        ).stdout
        util, mem = (float(x) for x in out.strip().splitlines()[0].split(","))
        return util, mem
    except Exception:
        return None


class GpuSampler:
    """nvidia-smi every 0.5 s on a thread; (timed, util, mem_mb) per sample."""

    def __init__(self) -> None:
        self.samples: list[tuple[bool, float, float]] = []
        self.timed = False
        self._stop = threading.Event()
        self._thread = threading.Thread(target=self._run, daemon=True)

    def start(self) -> None:
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        self._thread.join(timeout=15)

    def _run(self) -> None:
        while not self._stop.is_set():
            t0 = time.perf_counter()
            sample = read_gpu()
            if sample is not None:
                self.samples.append((self.timed, *sample))
            self._stop.wait(max(0.0, 0.5 - (time.perf_counter() - t0)))


def gpu_summary(samples):
    util = [u for timed, u, _ in samples if timed]
    mem = [m for _, _, m in samples]
    return (mean(util) if util else None), (max(mem) if mem else None), len(util)


def build_engine(model: Path):
    import onnxruntime as rt
    from kokoro_onnx import Kokoro

    from tts.kokoro import KokoroEngine

    session = rt.InferenceSession(str(model), providers=PROVIDERS)
    active = session.get_providers()
    if "CUDAExecutionProvider" not in active:
        raise RuntimeError(f"CUDAExecutionProvider not active: {active}")
    backend = Kokoro.from_session(session, str(VOICES))
    return KokoroEngine.from_session(backend, str(model), str(VOICES)), active


def run_timed(engines, split, texts, voice):
    """Synthesize every text once; split[k] threads share engines[k]."""
    jobs: queue.Queue[int] = queue.Queue()
    for i in range(len(texts)):
        jobs.put(i)
    audio: list = [None] * len(texts)
    ms = [0.0] * len(texts)
    errors: list[str] = []

    def worker(engine) -> None:
        while True:
            try:
                i = jobs.get_nowait()
            except queue.Empty:
                return
            t0 = time.perf_counter()
            try:
                audio[i] = engine.synth(texts[i], voice, 1.0)
            except Exception as exc:  # recorded, re-raised below
                errors.append(repr(exc))
                return
            ms[i] = 1000 * (time.perf_counter() - t0)

    threads = [
        threading.Thread(target=worker, args=(engine,))
        for engine, n in zip(engines, split)
        for _ in range(n)
    ]
    t0 = time.perf_counter()
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    wall = time.perf_counter() - t0
    if errors:
        raise RuntimeError("; ".join(errors[:3]))
    return wall, audio, ms


def diagnostic(engine, texts, voice) -> dict:
    same = []
    for _ in range(5):
        t0 = time.perf_counter()
        engine.synth(texts[2], voice, 1.0)
        same.append(1000 * (time.perf_counter() - t0))
    yes = []
    for _ in range(10):
        t0 = time.perf_counter()
        engine.synth("Yes.", voice, 1.0)
        yes.append(1000 * (time.perf_counter() - t0))
    return {
        "same_sentence_ms": same,
        "first_ms": same[0],
        "rest_mean_ms": mean(same[1:]),
        "yes_ms": yes,
        "yes_mean_ms": mean(yes),
    }


def child(work: Path, name: str, out: Path) -> None:
    from device import ensure_cuda_dlls

    ensure_cuda_dlls()
    import onnxruntime as rt

    model, split = CASES[name]
    texts = load_sentences(work)
    voice = narrator_voice(work)
    sampler = GpuSampler()
    base = read_gpu()
    sampler.start()
    try:
        t_load = time.perf_counter()
        engines, actives = [], []
        for _ in split:
            engine, active = build_engine(model)
            engines.append(engine)
            actives.append(active)
        load_s = time.perf_counter() - t_load
        for engine in engines:
            for text in texts[:2]:
                engine.synth(text, voice, 1.0)  # warm-up, untimed
        result = {
            "case": name,
            "model": model.name,
            "split": split,
            "voice": voice,
            "providers": actives[0],
            "onnxruntime": rt.__version__,
            "kokoro_onnx": importlib.metadata.version("kokoro-onnx"),
            "load_s": round(load_s, 2),
            "vram_base_mb": base[1] if base else None,
        }
        if name == "C":
            result.update(diagnostic(engines[0], texts, voice))
        else:
            sampler.timed = True
            wall, audio, ms = run_timed(engines, split, texts, voice)
            sampler.timed = False
            audio_s = sum(len(a) for a in audio) / SAMPLE_RATE
            result.update(
                sentences=len(texts),
                wall_s=wall,
                sent_per_s=len(texts) / wall,
                audio_s=audio_s,
                rtf=audio_s / wall,
                ms_mean=mean(ms),
                ms_p95=float(np.percentile(ms, 95)),
            )
            np.savez(out / f"audio_{name}.npz", *audio)
    finally:
        sampler.stop()
    util, peak, n_util = gpu_summary(sampler.samples)
    result.update(util_mean=util, util_samples=n_util, vram_peak_mb=peak)
    (out / f"case_{name}.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
    print(json.dumps(result))


def run_child(name: str, work: Path, out: Path) -> dict:
    log = out / f"log_{name}.txt"
    cmd = [
        sys.executable,
        str(Path(__file__).resolve()),
        str(work),
        "--case",
        name,
        "--out",
        str(out),
    ]
    t0 = time.perf_counter()
    with open(log, "w", encoding="utf-8") as fh:
        try:
            proc = subprocess.run(
                cmd,
                stdout=fh,
                stderr=subprocess.STDOUT,
                timeout=CASE_TIMEOUT_S,
                env={**os.environ, "PYTHONUTF8": "1"},
                cwd=str(ROOT),
            )
        except subprocess.TimeoutExpired:
            return {"status": f"TIMEOUT after {CASE_TIMEOUT_S} s", "log": str(log)}
    elapsed = time.perf_counter() - t0
    result_file = out / f"case_{name}.json"
    if proc.returncode != 0 or not result_file.exists():
        tail = log.read_text(encoding="utf-8", errors="replace").splitlines()[-8:]
        return {
            "status": f"ERROR rc={proc.returncode}",
            "tail": tail,
            "log": str(log),
            "elapsed_s": elapsed,
        }
    result = json.loads(result_file.read_text(encoding="utf-8"))
    result.update(status="OK", elapsed_s=elapsed)
    return result


def fmt(v, spec: str) -> str:
    return "-" if v is None else format(v, spec)


def print_table(results: dict) -> None:
    print()
    head = (
        f"{'case':<5}{'status':<10}{'wall_s':>8}{'sent/s':>8}{'RTF':>7}"
        f"{'mean_ms':>9}{'p95_ms':>9}{'VRAM_MB':>9}{'GPU%':>7}  providers"
    )
    print(head)
    print("-" * len(head))
    for name, r in results.items():
        if r.get("status") != "OK":
            print(f"{name:<5}{r.get('status', '?')}")
            continue
        if name == "C":
            continue
        provs = ",".join(p.replace("ExecutionProvider", "") for p in r["providers"])
        print(
            f"{name:<5}{'OK':<10}{r['wall_s']:>8.1f}{r['sent_per_s']:>8.3f}{r['rtf']:>7.2f}"
            f"{r['ms_mean']:>9.0f}{r['ms_p95']:>9.0f}{fmt(r['vram_peak_mb'], '.0f'):>9}"
            f"{fmt(r['util_mean'], '.1f'):>7}  {provs}"
        )
    c = results.get("C", {})
    if c.get("status") == "OK":
        print(
            f"C(i)  same sentence x5: first {c['first_ms']:.0f} "
            f"ms, runs 2-5 mean {c['rest_mean_ms']:.0f} ms"
        )
        print(f"C(ii) 'Yes.' x10: mean {c['yes_mean_ms']:.0f} ms, min {min(c['yes_ms']):.0f} ms")


def compare(ref, test, n: int):
    ratios, corrs = [], []
    for i in range(n):
        a = ref[f"arr_{i}"].astype(np.float64)
        b = test[f"arr_{i}"].astype(np.float64)
        ratios.append(len(b) / len(a))
        m = min(len(a), len(b))
        x, y = a[:m], b[:m]
        ok = m > 1 and x.std() > 0 and y.std() > 0
        corrs.append(float(np.corrcoef(x, y)[0, 1]) if ok else float("nan"))
    return ratios, corrs


def write_wav(path: Path, x: np.ndarray) -> None:
    pcm = (np.clip(x, -1.0, 1.0) * 32767).astype("<i2")
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(SAMPLE_RATE)
        w.writeframes(pcm.tobytes())


def quality(out: Path, texts: list[str], name: str, wav_dir: Path | None):
    ref = np.load(out / "audio_A1.npz")
    test = np.load(out / f"audio_{name}.npz")
    ratios, corrs = compare(ref, test, len(texts))
    valid = [c for c in corrs if not np.isnan(c)]
    summary = {
        "ratio_mean": mean(ratios),
        "ratio_min": min(ratios),
        "ratio_max": max(ratios),
        "corr_mean": mean(valid),
        "corr_median": float(np.median(valid)) if valid else float("nan"),
        "corr_min": min(valid) if valid else float("nan"),
        "corr_nan": len(corrs) - len(valid),
    }
    if wav_dir is not None:
        key = [c if not np.isnan(c) else -2.0 for c in corrs]
        lowest = sorted(range(len(corrs)), key=lambda i: key[i])[:3]
        for i in lowest:
            write_wav(wav_dir / f"s{i:02d}_fp32.wav", ref[f"arr_{i}"])
            write_wav(wav_dir / f"s{i:02d}_fp16.wav", test[f"arr_{i}"])
        summary["lowest_corr"] = [(i, round(corrs[i], 4), texts[i][:80]) for i in lowest]
    (out / f"quality_{name}.json").write_text(
        json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8"
    )
    return summary


def driver(work: Path) -> None:
    out = Path(tempfile.mkdtemp(prefix="auloud_render_levers_"))
    texts = load_sentences(work)
    voice = narrator_voice(work)
    (out / "sentences.json").write_text(
        json.dumps(texts, ensure_ascii=False, indent=1), encoding="utf-8"
    )
    print(f"out: {out}")
    print(f"voice {voice}, {len(texts)} sentences, {sum(map(len, texts))} chars")
    gpu = subprocess.run(
        ["nvidia-smi", "--query-gpu=name,driver_version", "--format=csv,noheader"],
        capture_output=True,
        text=True,
    ).stdout.strip()
    print(f"gpu: {gpu}")
    results: dict[str, dict] = {}
    for name, (model, split) in CASES.items():
        a1 = results.get("A1", {}).get("vram_peak_mb")
        b2 = results.get("B2", {}).get("vram_peak_mb")
        if name == "B3" and a1 is not None and b2 is not None:
            projected = b2 + (b2 - a1)
            if projected > VRAM_CAP_MB:
                results[name] = {
                    "status": f"SKIPPED: projected VRAM {projected:.0f} MB > {VRAM_CAP_MB} MB"
                }
                print(f"B3: {results[name]['status']}")
                continue
        t0 = time.perf_counter()
        results[name] = run_child(name, work, out)
        print(f"{name}: {results[name]['status']} ({time.perf_counter() - t0:.0f} s)", flush=True)
        if results[name]["status"].startswith("ERROR"):
            print("\n".join("    " + line for line in results[name]["tail"]))
    print_table(results)
    wav_dir = Path(tempfile.mkdtemp(prefix="auloud_fp16_probe_"))
    quality_out = {}
    for name in ("D1", "D8"):
        if (
            results.get(name, {}).get("status") == "OK"
            and results.get("A1", {}).get("status") == "OK"
        ):
            quality_out[name] = quality(out, texts, name, wav_dir if name == "D1" else None)
            print(
                f"\nfp16 quality {name} vs fp32 A1: "
                f"{json.dumps(quality_out[name], indent=1, ensure_ascii=False)}"
            )
    print(f"\nWAV pairs (fp32 then fp16): {wav_dir}")
    (out / "summary.json").write_text(
        json.dumps(
            {"results": results, "quality": quality_out}, indent=2, ensure_ascii=False, default=str
        ),
        encoding="utf-8",
    )
    print(f"summary: {out / 'summary.json'}")


def main() -> None:
    ap = argparse.ArgumentParser(description="Kokoro render-lever probe (throwaway).")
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
