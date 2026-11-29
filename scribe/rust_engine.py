"""Rust orchestrator integration for scribe build.

Writes a build manifest, runs the Rust orchestrator, consumes its stdout
events and raises on failure. Results are informational only: the audio
the workers wrote lands in the sentence cache, which is what Python reads
back when it assembles the bundle.
"""
from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Callable

from manifest import write_manifest

# D-217: 2 workers x 4 threads peaked at 5282 MiB (about 2641 each); idle free on the 6141 MiB card is 5921 MB.
PER_WORKER_MB = 2650
VRAM_HEADROOM_MB = 500
DEFAULT_WORKER_THREADS = 4
MAX_RUST_WORKERS = 4


def find_orchestrator_binary(root: Path | None = None) -> str | None:
    """Locate the scribe-orchestrator binary, or ``None``.

    The newest built binary (by mtime) wins, so a fresh debug build is not
    hidden by an older release one. ``root`` is the repo root (tests pass one).
    """
    env = os.environ.get("SCRIBE_ORCHESTRATOR")
    if env and Path(env).is_file():
        return env
    # Cargo's workspace target dir lives at scribe-rs/target; a standalone
    # build of the package puts it in scribe-rs/scribe-orchestrator/target.
    repo = root or Path(__file__).resolve().parent.parent
    package = repo / "scribe-rs" / "scribe-orchestrator"
    exe = "scribe-orchestrator.exe" if os.name == "nt" else "scribe-orchestrator"
    candidates = [
        target / profile / exe
        for target in (package.parent / "target", package / "target")
        for profile in ("debug", "release")
    ]
    built = [path for path in candidates if path.is_file()]
    if built:
        return str(max(built, key=lambda path: path.stat().st_mtime))
    return shutil.which("scribe-orchestrator")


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
) -> None:
    """Fill the sentence cache through the Rust orchestrator.

    Raises :class:`RuntimeError` when the binary is missing, the orchestrator
    reports an error, or it exits non-zero. Progress events are forwarded to
    ``progress_listener`` as they arrive; non-JSON lines (logs) are ignored.
    """
    binary = find_orchestrator_binary()
    if binary is None:
        raise RuntimeError(
            "scribe-orchestrator binary not found; set SCRIBE_ORCHESTRATOR or build with cargo"
        )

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
        "--manifest", str(manifest_path),
        "--workers", str(workers),
        "--batch-size", str(batch_size),
        "--python", sys.executable,
        "--worker-dir", str(Path(__file__).resolve().parent),
        "--results", str(work_dir / "build_results.json"),
    ]
    if worker_threads > 1:
        # Sent only above 1, so a default build keeps the pre-RP2 command line.
        cmd += ["--worker-threads", str(worker_threads)]

    error: str | None = None
    # stderr stays inherited: the orchestrator and its workers log there, and
    # a piped-but-unread stderr would block them once the pipe fills.
    with subprocess.Popen(cmd, stdout=subprocess.PIPE) as proc:
        for raw in proc.stdout or ():
            line = raw.decode("utf-8", "replace").strip()
            if not line:
                continue
            try:
                event = json.loads(line)
            except json.JSONDecodeError:
                continue
            if event.get("type") == "error":
                # Keep draining stdout so the child cannot block on a full pipe.
                error = error or str(event.get("message", "orchestrator error"))
            elif progress_listener is not None:
                progress_listener(event)
        proc.wait()

    if error is not None:
        raise RuntimeError(error)
    if proc.returncode != 0:
        raise RuntimeError(f"orchestrator failed (exit {proc.returncode})")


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


def plan_rust_layout(free_mb: int | None) -> tuple[int, int] | None:
    """(workers, threads) that fit in free VRAM, or None when not even one worker fits."""
    if free_mb is None or free_mb - VRAM_HEADROOM_MB < PER_WORKER_MB:
        return None
    return _max_workers(free_mb), DEFAULT_WORKER_THREADS


def fit_workers(requested: int, free_mb: int | None) -> tuple[int, str | None]:
    """Cap an explicit --workers to what fits; unknown VRAM keeps the request."""
    if free_mb is None:
        return requested, None
    fit = _max_workers(free_mb)
    if requested <= fit:
        return requested, None
    return fit, f"--workers {requested} needs more VRAM than {free_mb} MB free; using {fit}"
