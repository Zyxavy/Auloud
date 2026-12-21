"""Rust orchestrator integration for scribe build.

Writes a build manifest, runs the Rust orchestrator, consumes its stdout
events and raises on failure. Results are informational only: the audio
the workers wrote lands in the sentence cache, which is what Python reads
back when it assembles the bundle.
"""

from __future__ import annotations

import hashlib
import json
import os
import queue
import shutil
import subprocess
import sys
import threading
from pathlib import Path
from typing import Callable, NamedTuple

from manifest import write_manifest
from progress import make_synth_progress
from range_trace import event as trace_event

# D-217: 2 workers x 4 threads peaked at 5282 MiB (about 2641 each).
# Idle free on the 6141 MiB card is 5921 MB.
PER_WORKER_MB = 2650
VRAM_HEADROOM_MB = 500
DEFAULT_WORKER_THREADS = 4
MAX_RUST_WORKERS = 4
#: Auto runs exactly this many rust workers (the D-217 layout) and needs that many to fit free VRAM.
AUTO_WORKERS = 2
#: How often a silent orchestrator is checked for a stop request
#: and how long a stopped one gets to exit.
STOP_POLL_S = 0.5
STOP_GRACE_S = 5.0


def _installed_release(helper: Path) -> str | None:
    binary = helper / "scribe-orchestrator.exe"
    try:
        manifest = json.loads((helper / "helper-manifest.json").read_bytes())
        version = manifest["scribe"]["version"]
        release = manifest["orchestrator"]
        if not isinstance(version, str) or not version or release["version"] != version:
            return None
        if release["profile"] != "release":
            return None
        with binary.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        return str(binary) if release["sha256"] == digest else None
    except (OSError, ValueError, KeyError, TypeError):
        return None


def find_orchestrator_binary(root: Path | None = None) -> str | None:
    """Use the bundled release in an installation, or prefer release builds in a checkout."""
    python = Path(sys.executable).parent
    helper = python.parent
    if (
        root is None
        and python.name.lower() == "python"
        and (helper.name.lower() == "helper" or (helper / "helper-manifest.json").is_file())
    ):
        return _installed_release(helper)

    env = os.environ.get("SCRIBE_ORCHESTRATOR")
    if env and Path(env).is_file():
        return env
    # Cargo's workspace target dir lives at scribe-rs/target; a standalone
    # build of the package puts it in scribe-rs/scribe-orchestrator/target.
    repo = root or Path(__file__).resolve().parent.parent
    package = repo / "scribe-rs" / "scribe-orchestrator"
    exe = "scribe-orchestrator.exe" if os.name == "nt" else "scribe-orchestrator"
    for profile in ("release", "debug"):
        for target in (package.parent / "target", package / "target"):
            binary = target / profile / exe
            if binary.is_file():
                return str(binary)
    return shutil.which("scribe-orchestrator")


def _pump_lines(stream, out: queue.Queue) -> None:
    """Copy orchestrator stdout lines to ``out``; ``None`` marks the end of the stream."""
    try:
        for raw in stream or ():
            out.put(raw)
    finally:
        out.put(None)


def _terminate(proc: subprocess.Popen) -> None:
    proc.terminate()
    try:
        proc.wait(timeout=STOP_GRACE_S)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.wait()


def _stop_error() -> Exception:
    from build import BuildStoppedError  # lazy: build imports this module

    return BuildStoppedError("build: stopped: rust orchestrator terminated (sentence cache kept)")


def run_rust_build(
    *,
    book_id: str,
    chapters: list[dict],
    models_dir: str,
    device: str,
    work_dir: Path | str,
    cache_dir: str,
    workers: int = 2,
    batch_size: int = 32,
    worker_threads: int = 1,
    progress_listener: Callable[[dict], None] | None = None,
    stopped_fn: Callable[[], bool] | None = None,
    chapter_ready: Callable[[int], None] | None = None,
    on_idle: Callable[[], None] | None = None,
) -> None:
    """Fill the sentence cache through the Rust orchestrator.

    Raises :class:`RuntimeError` when the binary is missing, the orchestrator
    reports an error, or it exits non-zero. Batch progress is forwarded to
    ``progress_listener`` as ``synth_progress`` events. A chapter callback admits
    one complete source chapter for assembly before the next acknowledgement.
    The idle callback collects completed encodes during long synthesis batches.
    When ``stopped_fn`` turns true the orchestrator is terminated (its workers
    die with its Job Object) and :class:`build.BuildStoppedError` is raised;
    the sentence cache keeps every file that finished.
    """
    binary = find_orchestrator_binary()
    if binary is None:
        raise RuntimeError(
            "scribe-orchestrator binary not found; set SCRIBE_ORCHESTRATOR or build with cargo"
        )
    if stopped_fn is not None and stopped_fn():
        raise _stop_error()

    work_dir = Path(work_dir)
    manifest_path = write_manifest(
        work_dir / "build_manifest.json",
        book_id=book_id,
        chapters=chapters,
        models_dir=models_dir,
        device=device,
        cache_dir=cache_dir,
        workers=workers,
        batch_size=batch_size,
    )
    cmd = [
        binary,
        "--manifest",
        str(manifest_path),
        "--workers",
        str(workers),
        "--batch-size",
        str(batch_size),
        "--python",
        sys.executable,
        "--worker-dir",
        str(Path(__file__).resolve().parent),
        "--results",
        str(work_dir / "build_results.json"),
    ]
    if worker_threads > 1:
        # Sent only above 1, so a default build keeps the pre-RP2 command line.
        cmd += ["--worker-threads", str(worker_threads)]
    pending = {chapter["index"] for chapter in chapters}
    if chapter_ready is not None:
        cmd.append("--chapter-ready")

    error: str | None = None
    lines: queue.Queue = queue.Queue()
    # stderr stays inherited: the orchestrator and its workers log there, and
    # a piped-but-unread stderr would block them once the pipe fills.
    stdin = subprocess.PIPE if chapter_ready is not None else None
    with subprocess.Popen(cmd, stdin=stdin, stdout=subprocess.PIPE) as proc:
        # A reader thread keeps stdout drained and lets this loop poll for a stop
        # even while the orchestrator is silent.
        threading.Thread(target=_pump_lines, args=(proc.stdout, lines), daemon=True).start()
        try:
            while True:
                if stopped_fn is not None and stopped_fn():
                    raise _stop_error()
                try:
                    raw = lines.get(timeout=STOP_POLL_S)
                except queue.Empty:
                    if on_idle is not None:
                        on_idle()
                    continue
                if raw is None:
                    break
                line = raw.decode("utf-8", "replace").strip()
                if not line:
                    continue
                try:
                    event = json.loads(line)
                except json.JSONDecodeError as exc:
                    if chapter_ready is not None:
                        raise RuntimeError("invalid orchestrator event") from exc
                    continue
                if not isinstance(event, dict):
                    raise RuntimeError("invalid orchestrator event")
                kind = event.get("type")
                if kind == "error":
                    error = error or str(event.get("message", "orchestrator error"))
                elif kind == "chapter_ready" and chapter_ready is not None:
                    index = event.get("chapter")
                    if type(index) is not int or index not in pending:
                        raise RuntimeError(f"unexpected ready chapter: {index!r}")
                    pending.remove(index)
                    trace_event("chapter_ready", chapter=index)
                    chapter_ready(index)
                    proc.stdin.write(b"ok\n")
                    proc.stdin.flush()
                elif kind == "progress" and progress_listener is not None:
                    done, total = event.get("done"), event.get("total")
                    if done is None or total is None:
                        continue
                    progress_listener(
                        make_synth_progress(done, total, event.get("rtf"), event.get("eta_s"))
                    )
            proc.wait()
        finally:
            # Covers a stop, a failing listener or any other exception: no orphan worker tree.
            if proc.poll() is None:
                _terminate(proc)

    if error is not None:
        raise RuntimeError(error)
    if proc.returncode != 0:
        raise RuntimeError(f"orchestrator failed (exit {proc.returncode})")
    if chapter_ready is not None and pending:
        raise RuntimeError(f"orchestrator omitted ready chapters: {sorted(pending)}")


def rendered_sentences(results_path: Path | str) -> int:
    """Count synthesized sentences in the results file, excluding cache hits. Default to zero."""
    try:
        data = json.loads(Path(results_path).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return 0
    return sum(
        1
        for chapter in data.get("chapters", [])
        for item in chapter.get("results", [])
        if item.get("cache_hit") is False
    )


def free_vram_mb() -> int | None:
    """Free VRAM of the first NVIDIA GPU in MiB, or None when it cannot be read."""
    try:
        out = subprocess.run(
            ["nvidia-smi", "--query-gpu=memory.free", "--format=csv,noheader,nounits"],
            capture_output=True,
            text=True,
            timeout=10,
            check=False,
        )
        if out.returncode != 0:
            return None
        return int(out.stdout.splitlines()[0].strip())
    except (OSError, subprocess.SubprocessError, ValueError, IndexError):
        return None


def _max_workers(free_mb: int) -> int:
    return max(1, min(MAX_RUST_WORKERS, (free_mb - VRAM_HEADROOM_MB) // PER_WORKER_MB))


def plan_rust_layout(
    free_mb: int | None, *, max_workers: int = MAX_RUST_WORKERS, min_workers: int = 1
) -> tuple[int, int] | None:
    """(workers, threads) that fit in free VRAM, or None when fewer than ``min_workers`` fit."""
    if free_mb is None:
        return None
    fit = (free_mb - VRAM_HEADROOM_MB) // PER_WORKER_MB
    if fit < min_workers:
        return None
    return min(max_workers, fit), DEFAULT_WORKER_THREADS


def fit_workers(requested: int, free_mb: int | None) -> tuple[int, str | None]:
    """Cap an explicit --workers to what fits; unknown VRAM keeps the request."""
    if free_mb is None:
        return requested, None
    fit = _max_workers(free_mb)
    if requested <= fit:
        return requested, None
    return fit, f"--workers {requested} needs more VRAM than {free_mb} MB free; using {fit}"


class RenderBackend(NamedTuple):
    engine: str
    workers: int
    threads: int
    reason: str


def resolve_engine(
    requested: str,
    device: str,
    binary: str | None,
    free_mb: int | None,
    explicit_workers: int | None,
    explicit_threads: int | None,
    *,
    render_speed: str,
    tier_workers: int,
) -> RenderBackend:
    """Pick the engine for one build and explain the decision.

    ``auto`` takes rust only when the binary exists, the device is not cpu,
    two workers (AUTO_WORKERS) fit in free VRAM and the render is not ``slow``;
    otherwise python at the ``--render-speed`` tier. Explicit workers and threads
    always win, and rust workers are capped to free VRAM.
    """
    layout = (
        plan_rust_layout(free_mb)
        if requested == "rust"
        else plan_rust_layout(free_mb, max_workers=AUTO_WORKERS, min_workers=AUTO_WORKERS)
    )
    if requested == "rust":
        use_rust, why = True, "--engine rust"
    elif requested == "python":
        use_rust, why = False, "--engine python"
    else:
        blocker = (
            "no orchestrator binary"
            if binary is None
            else "device cpu"
            if device == "cpu"
            else "render-speed slow"
            if render_speed == "slow"
            else "VRAM unknown"
            if free_mb is None
            else "too little free VRAM for two workers"
            if layout is None
            else None
        )
        use_rust, why = blocker is None, blocker or "fits free VRAM"
    if not use_rust:
        workers = explicit_workers if explicit_workers is not None else tier_workers
        return RenderBackend("python", workers, 1, why)
    workers, threads = layout or (1, DEFAULT_WORKER_THREADS)
    warning = None
    if explicit_workers is not None:
        workers, warning = fit_workers(explicit_workers, free_mb)
    if explicit_threads is not None:
        threads = explicit_threads
    vram = f"{free_mb / 1024:.1f} GB free VRAM" if free_mb is not None else "VRAM unknown"
    return RenderBackend("rust", workers, threads, warning or vram)
