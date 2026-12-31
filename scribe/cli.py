# Auloud Scribe - turns ebooks into multi-voice audiobooks (PC tool).
# Copyright (C) 2026 Zyxavy
#
# This program is free software: you can redistribute it and/or modify
# it under the terms of the GNU Affero General Public License as published by
# the Free Software Foundation, either version 3 of the License, or
# (at your option) any later version.
#
# This program is distributed in the hope that it will be useful,
# but WITHOUT ANY WARRANTY; without even the implied warranty of
# MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
# GNU Affero General Public License for more details.
#
# You should have received a copy of the GNU Affero General Public License
# along with this program.  If not, see <https://www.gnu.org/licenses/>.

"""Auloud Scribe command line interface (thin typer wrapper, no logic).

Feature code lives in the library subpackages (``extract/``, ``text/``,
``tts/``, ``audio/``, ``bundle/``, ``draft.py``, ``build.py``); this module
only parses arguments, runs environment checks, and delegates. SW1 ships
``doctor`` (plus ``version``); ``draft`` arrived in SW5, ``build`` and
``inspect`` in SW9; MV0 adds ``voices`` and the ``doctor`` spaCy check.
"""

from __future__ import annotations

import importlib.metadata
import importlib.util
import os
import shutil
import subprocess
import sys
from dataclasses import asdict, dataclass
from enum import Enum
from pathlib import Path

import typer

# Library modules use flat top-level imports (``from bundle.models import``),
# which resolve in dev via ``pythonpath=["."]``. The installed console script
# has no CWD on sys.path, so add this file's own directory: it mirrors the
# flat tree (draft.py, extract/, text/, ...) both in the source tree and in
# the installed ``scribe/`` package. Harmless duplicate entry in dev.
sys.path.insert(0, str(Path(__file__).resolve().parent))

import cli_render
from cli_send import send

__version__ = "4.1.0"

app = typer.Typer(
    name="scribe",
    help="Auloud Scribe: turn ebooks into multi-voice audiobooks.",
    no_args_is_help=True,
)

app.command("review")(cli_render.review)
app.command()(send)

MIN_PYTHON: tuple[int, int] = (3, 11)

FFMPEG_HELP = (
    "Install ffmpeg (provides both ffmpeg and ffprobe), then re-run "
    "`scribe doctor`:\n"
    "  winget install ffmpeg\n"
    "Then make sure `ffmpeg.exe` and `ffprobe.exe` are on PATH "
    "(a new terminal picks PATH up)."
)

ESPEAK_MSI_PATH = Path(r"C:\Program Files\eSpeak NG\espeak-ng.exe")
ESPEAK_HELP = (
    "Install espeak-ng 1.52.0 from "
    "https://github.com/espeak-ng/espeak-ng/releases "
    "(use the .msi, keep the default install path), then re-run "
    "`scribe doctor`."
)

ENGINE_HELP = (
    "The Kokoro ONNX runtime is wired up in SW6. To install it now:\n"
    "  uv pip install kokoro-onnx onnxruntime\n"
    "(`doctor` only probes; it never installs or downloads anything.)"
)

MODEL_FILES: tuple[str, ...] = ("kokoro-v1.0.onnx", "voices-v1.0.bin")
MODELS_HELP = (
    "Place the Kokoro model files in the models dir "
    "(SW0 used kokoro-v1.0.onnx + voices-v1.0.bin from "
    "https://github.com/thewh1teagle/kokoro-onnx/releases). "
    "`doctor` never downloads anything."
)

PYMUPDF_HELP = (
    "PyMuPDF is a pinned dependency (PDF text extraction): run `uv sync` "
    "in scribe/, then re-run `scribe doctor`."
)

PIPER_HELP = (
    "Piper is the optional second TTS engine (Slice 8 SW1): run `uv sync` "
    "in scribe/, then place <voice>.onnx + <voice>.onnx.json pairs in "
    "<models-dir>/piper/ (e.g. from https://huggingface.co/rhasspy/piper-voices). "
    "`doctor` never downloads anything."
)

UI_EXTRA_HINT = (
    "The UI needs the optional 'ui' extra: run `uv sync --extra ui` "
    "in scribe/, then re-run the command."
)

SPACY_MODEL_HELP = (
    "The spaCy English model (about 12 MB) is URL-pinned in "
    "pyproject.toml + uv.lock; run `uv sync` in scribe/ first, "
    "then re-run `scribe doctor`.\n"
    "Offline fallback only: `uv run python -m spacy download en_core_web_sm`\n"
    "(a plain download is wiped by the next `uv sync`)."
)

PASS = "PASS"
FAIL = "FAIL"
INFO = "INFO"


def _require_ui_extra(cmd: str) -> None:
    """Fail loudly when FastAPI/uvicorn are missing (both ui commands)."""
    if importlib.util.find_spec("fastapi") is None or importlib.util.find_spec("uvicorn") is None:
        typer.echo(f"{cmd} failed: the 'ui' extra is not installed.\n{UI_EXTRA_HINT}", err=True)
        raise typer.Exit(code=1)


@dataclass
class CheckResult:
    """Outcome of one `doctor` check."""

    name: str
    status: str  # PASS | FAIL | INFO
    detail: str
    hint: str = ""


def _first_line(output: str) -> str:
    for line in output.splitlines():
        stripped = line.strip()
        if stripped:
            return stripped
    return ""


def _run_version(argv: list[str], timeout_s: float = 10.0) -> str | None:
    """Run ``argv`` and return the first line of combined output, or None.

    External tools are only ever executed as subprocesses, never linked.
    """
    try:
        completed = subprocess.run(
            argv,
            capture_output=True,
            text=True,
            timeout=timeout_s,
            check=False,
        )
    except (FileNotFoundError, OSError):
        return None
    except subprocess.TimeoutExpired:
        return None
    combined = (completed.stdout or "") + "\n" + (completed.stderr or "")
    return _first_line(combined)


def check_python(min_version: tuple[int, int] = MIN_PYTHON) -> CheckResult:
    """Check the running interpreter meets the minimum version."""
    current = (sys.version_info.major, sys.version_info.minor, sys.version_info.micro)
    detail = (
        f"{current[0]}.{current[1]}.{current[2]} (requires >={min_version[0]}.{min_version[1]})"
    )
    if (current[0], current[1]) >= (min_version[0], min_version[1]):
        return CheckResult(name="python", status=PASS, detail=detail)
    return CheckResult(
        name="python",
        status=FAIL,
        detail=detail,
        hint="Install Python 3.11+ from https://www.python.org/downloads/ "
        "(tick 'Add python.exe to PATH'), or let `uv` provision it: "
        "`uv python install 3.12`.",
    )


def check_tool(name: str, version_args: list[str], help_text: str) -> CheckResult:
    """Check a ``<name>`` CLI tool is on PATH and reports a version."""
    found = shutil.which(name)
    if found is None:
        return CheckResult(name=name, status=FAIL, detail="not found on PATH", hint=help_text)
    version = _run_version([found, *version_args])
    if not version:
        return CheckResult(
            name=name,
            status=FAIL,
            detail=f"found at {found} but did not respond",
            hint="It may be broken; reinstall it, then re-run `scribe doctor`.\n" + help_text,
        )
    short = version if len(version) <= 80 else version[:77] + "..."
    return CheckResult(name=name, status=PASS, detail=f"{short} [{found}]")


def check_espeak_ng(msi_path: Path = ESPEAK_MSI_PATH) -> CheckResult:
    """Check espeak-ng via PATH or the default .msi install location."""
    on_path = shutil.which("espeak-ng")
    if on_path is not None:
        version = _run_version([on_path, "--version"])
        if not version:
            return CheckResult(
                name="espeak-ng",
                status=FAIL,
                detail=f"found at {on_path} but did not respond",
                hint="It may be broken; reinstall it, then re-run `scribe doctor`.\n" + ESPEAK_HELP,
            )
        return CheckResult(name="espeak-ng", status=PASS, detail=f"{version} [{on_path}]")
    if msi_path.is_file():
        version = _run_version([str(msi_path), "--version"])
        if not version:
            return CheckResult(
                name="espeak-ng",
                status=FAIL,
                detail=f"found at {msi_path} but did not respond",
                hint="It may be broken; reinstall it, then re-run `scribe doctor`.\n" + ESPEAK_HELP,
            )
        return CheckResult(name="espeak-ng", status=PASS, detail=version)
    return CheckResult(
        name="espeak-ng",
        status=FAIL,
        detail="not on PATH and not at the default .msi path",
        hint=ESPEAK_HELP,
    )


def check_engine() -> CheckResult:
    """Check the chosen TTS runtime (Kokoro via kokoro-onnx, D-023).

    Probes importability only; the engine dependency itself lands in SW6,
    so a missing engine is a graceful FAIL with install help, never an error.
    """
    if importlib.util.find_spec("kokoro_onnx") is None:
        return CheckResult(
            name="tts-engine",
            status=FAIL,
            detail="kokoro-onnx not importable (expected before SW6)",
            hint=ENGINE_HELP,
        )
    try:
        dist_version = importlib.metadata.version("kokoro-onnx")
    except importlib.metadata.PackageNotFoundError:
        dist_version = "unknown version"
    return CheckResult(
        name="tts-engine",
        status=PASS,
        detail=f"kokoro-onnx {dist_version} importable",
    )


def check_models(models_dir: Path) -> CheckResult:
    """Check the Kokoro model files exist under ``models_dir`` (no download)."""
    missing = [name for name in MODEL_FILES if not (models_dir / name).is_file()]
    if not missing:
        return CheckResult(
            name="models",
            status=PASS,
            detail=f"{', '.join(MODEL_FILES)} present in {models_dir}",
        )
    return CheckResult(
        name="models",
        status=FAIL,
        detail=f"missing in {models_dir}: {', '.join(missing)}",
        hint=MODELS_HELP,
    )


def check_piper_models(models_dir: Path) -> CheckResult:
    """Check Piper voices exist under ``models_dir/piper`` (SW1, optional).

    Piper is the second engine, so absence is INFO (never FAIL): the Kokoro
    path is unaffected. A present-but-unreadable runtime is FAIL with the
    sync hint; a present runtime with no voices is INFO naming the dir.
    """
    if importlib.util.find_spec("piper") is None:
        return CheckResult(
            name="piper-models",
            status=FAIL,
            detail="piper-tts not importable (pinned dependency, SW1)",
            hint=PIPER_HELP,
        )
    from tts.piper import PIPER_DIR_NAME, discover_voices

    voices = discover_voices(models_dir)
    piper_dir = models_dir / PIPER_DIR_NAME
    if not voices:
        return CheckResult(
            name="piper-models",
            status=INFO,
            detail=f"no <voice>.onnx + <voice>.onnx.json pairs in {piper_dir} (optional)",
            hint=PIPER_HELP,
        )
    return CheckResult(
        name="piper-models",
        status=PASS,
        detail=f"{len(voices)} voice(s) in {piper_dir}: {', '.join(sorted(voices))}",
    )


def check_spacy() -> CheckResult:
    """Check spaCy plus the en_core_web_sm model (MV0; MV3 attributes with it).

    Reports present + versions, proven by loading the pipeline and parsing
    one short sentence. A missing model is a graceful FAIL with the
    download command, never an error.
    """
    try:
        from text.nlp import MODEL_NAME, load_model, model_version
    except ImportError as exc:
        return CheckResult(
            name="spacy",
            status=FAIL,
            detail=f"scribe install broken: cannot import text.nlp ({exc})",
            hint="The installed scribe wheel is missing text.nlp; reinstall it with "
            "`uv sync --reinstall-package auloud-scribe` in scribe/, "
            "then re-run `scribe doctor`.",
        )

    try:
        import spacy
    except ImportError:
        return CheckResult(
            name="spacy",
            status=FAIL,
            detail="spacy not importable",
            hint="spacy is a pinned dependency: run `uv sync` in scribe/, "
            "then re-run `scribe doctor`.",
        )
    spacy_ver = spacy.__version__
    try:
        nlp = load_model()
        doc = nlp("The quick brown fox jumps.")
        if len(doc) == 0:
            raise ValueError("model parsed zero tokens")
        model_ver = model_version() or "unknown version"
    except (OSError, ImportError, ValueError) as exc:
        return CheckResult(
            name="spacy",
            status=FAIL,
            detail=f"spacy {spacy_ver} present but model {MODEL_NAME} missing/unreadable ({exc})",
            hint=SPACY_MODEL_HELP,
        )
    return CheckResult(
        name="spacy",
        status=PASS,
        detail=f"spacy {spacy_ver} + {MODEL_NAME} {model_ver} (parse ok)",
    )


def check_pymupdf() -> CheckResult:
    """Check PyMuPDF imports and can open a document (CP5 PDF extraction).

    Probes importability plus a real in-memory open, mirroring the spaCy
    check's prove-it-parses ethos. Missing is a graceful FAIL with the
    sync hint, never an error.
    """
    try:
        import pymupdf
    except ImportError:
        return CheckResult(
            name="pymupdf",
            status=FAIL,
            detail="pymupdf not importable",
            hint=PYMUPDF_HELP,
        )
    version = getattr(pymupdf, "__version__", None) or "unknown version"
    try:
        doc = pymupdf.open()
        doc.close()
    except Exception as exc:
        return CheckResult(
            name="pymupdf",
            status=FAIL,
            detail=f"pymupdf {version} present but cannot open a document ({exc})",
            hint="The install may be broken; reinstall it with "
            "`uv sync --reinstall-package pymupdf` in scribe/, "
            "then re-run `scribe doctor`.",
        )
    return CheckResult(
        name="pymupdf",
        status=PASS,
        detail=f"pymupdf {version} (open ok)",
    )


def check_ui() -> CheckResult:
    """Check the UI extra (FastAPI + uvicorn) imports (Slice 6 UI2).

    Probes importability plus versions, mirroring the engine check: a
    missing extra is a graceful FAIL with the sync hint, never an error.
    """
    if importlib.util.find_spec("fastapi") is None:
        return CheckResult(
            name="ui",
            status=FAIL,
            detail="fastapi not importable (ui extra not installed)",
            hint=UI_EXTRA_HINT,
        )
    if importlib.util.find_spec("uvicorn") is None:
        return CheckResult(
            name="ui",
            status=FAIL,
            detail="uvicorn not importable (ui extra not installed)",
            hint=UI_EXTRA_HINT,
        )
    if importlib.util.find_spec("ui.app") is None:
        return CheckResult(
            name="ui",
            status=FAIL,
            detail="scribe install broken: ui.app missing",
            hint="The installed scribe wheel is missing the ui package; "
            "reinstall it with `uv sync --reinstall-package auloud-scribe` "
            "in scribe/, then re-run `scribe doctor`.",
        )
    try:
        fastapi_ver = importlib.metadata.version("fastapi")
    except importlib.metadata.PackageNotFoundError:
        fastapi_ver = "unknown version"
    try:
        uvicorn_ver = importlib.metadata.version("uvicorn")
    except importlib.metadata.PackageNotFoundError:
        uvicorn_ver = "unknown version"
    return CheckResult(
        name="ui",
        status=PASS,
        detail=f"fastapi {fastapi_ver} + uvicorn {uvicorn_ver} (import ok)",
    )


def check_gpu() -> CheckResult:
    """Report NVIDIA/CUDA presence. Informational: CPU-only builds work (SW0)."""
    from gpu_overlay import detect_gpu

    _, line = detect_gpu()
    if line is None:
        return CheckResult(
            name="gpu",
            status=INFO,
            detail="no NVIDIA GPU detected; CPU rendering is available",
        )
    short = line if len(line) <= 100 else line[:97] + "..."
    return CheckResult(name="gpu", status=PASS, detail=short)


def _doctor_resource_detail() -> str:
    # Detected providers.
    try:
        import onnxruntime as _rt  # type: ignore[import-untyped]

        providers = list(_rt.get_available_providers())
    except Exception:
        providers = ["CPUExecutionProvider"]
    # Physical cores.
    try:
        from tts.governance import physical_cores as _pc

        cores = _pc()
    except Exception:
        import os as _os

        cores = _os.cpu_count() or 1
    # Free RAM.
    try:
        from tts.governance import _available_memory_bytes as _amb

        free_bytes = _amb()
    except Exception:
        free_bytes = 8 * 1024 * 1024 * 1024
    free_mb = free_bytes // (1024 * 1024)
    # Recommended concurrency: `--workers` (chapters sharing one ORT session).
    rec_workers = min(8, max(1, cores))
    return (
        f"providers={providers}; physical_cores={cores}; "
        f"free_ram={free_mb} MB; "
        f"recommended --workers={rec_workers}"
    )


def _check_resources(name: str) -> CheckResult:
    return CheckResult(name=name, status=PASS, detail=_doctor_resource_detail())


def check_workers() -> CheckResult:
    return _check_resources("workers")


def check_orchestrator() -> CheckResult:
    """Doctor row: is the Rust orchestrator binary there?"""
    from rust_engine import find_orchestrator_binary

    binary = find_orchestrator_binary()
    if binary:
        return CheckResult(name="orchestrator", status=PASS, detail=f"binary: {binary}")
    return CheckResult(
        name="orchestrator",
        status=INFO,
        detail="not found (set SCRIBE_ORCHESTRATOR or build with cargo); builds use python",
    )


def check_resources() -> CheckResult:
    return _check_resources("resources")


def check_memory() -> CheckResult:
    return _check_resources("memory")


def check_concurrency() -> CheckResult:
    return _check_resources("concurrency")


class DoctorProfile(str, Enum):
    full = "full"
    build = "build"


def run_checks(models_dir: Path, profile: DoctorProfile = DoctorProfile.full) -> list[CheckResult]:
    """Run every `doctor` check in display order."""
    return [
        check_python(),
        check_tool("ffmpeg", ["-version"], FFMPEG_HELP),
        check_tool("ffprobe", ["-version"], FFMPEG_HELP),
        check_espeak_ng(),
        check_engine(),
        check_models(models_dir),
        check_piper_models(models_dir),
        check_spacy(),
        check_pymupdf(),
        *([check_ui()] if profile == DoctorProfile.full else []),
        check_gpu(),
        check_workers(),
        check_orchestrator(),
    ]


def format_table(results: list[CheckResult]) -> str:
    """Render results as a plain-text table (no extra deps beyond typer)."""
    name_w = max([len("CHECK")] + [len(r.name) for r in results])
    status_w = max([len("STATUS")] + [len(r.status) for r in results])
    header = f"{'CHECK':<{name_w}}  {'STATUS':<{status_w}}  DETAIL"
    lines = [header, "-" * len(header)]
    for result in results:
        lines.append(f"{result.name:<{name_w}}  {result.status:<{status_w}}  {result.detail}")
    return "\n".join(lines)


@app.command()
def doctor(
    profile: DoctorProfile = typer.Option(DoctorProfile.full, "--for"),
    models_dir: Path = typer.Option(
        Path("models"),
        "--models-dir",
        help="Directory holding kokoro-v1.0.onnx + voices-v1.0.bin.",
    ),
) -> None:
    """Check Python, ffmpeg/ffprobe, espeak-ng, TTS engine, models, spaCy,
    PyMuPDF, UI extra, GPU."""
    results = run_checks(models_dir, profile)
    typer.echo(format_table(results))
    failures = [r for r in results if r.status == FAIL]
    if not failures:
        typer.echo("\nAll required checks passed.")
        return
    typer.echo("\nTo fix:")
    for result in failures:
        typer.echo(f"\n[{result.name}] {result.detail}\n{result.hint}")
    raise typer.Exit(code=1)


@app.command()
def draft(
    ctx: typer.Context,
    book: Path = typer.Argument(
        ...,
        exists=True,
        dir_okay=False,
        readable=True,
        help="EPUB or PDF file to draft from.",
    ),
    work_dir: Path = typer.Option(
        Path(".scribe"),
        "--work-dir",
        help="Work folder root; writes <work-dir>/<book-id>/ under it.",
    ),
) -> dict | None:
    """Parse, split, and write the work folder (script, cast, report)."""
    from draft import DraftError, run_draft

    try:
        result = run_draft(book, work_root=work_dir)
    except DraftError as exc:
        cli_render.fail(ctx, f"draft failed: {exc}")
    if ctx.obj == "json":
        return cli_render.draft_data(result)
    typer.echo(f"book id: {result.book_id}")
    typer.echo(f"title: {result.title}")
    typer.echo(f"chapters: {len(result.chapters)}  sentences: {result.total_sentences}")
    typer.echo(f"words: {result.total_words}  drops: {len(result.drops)}")
    typer.echo(f"work folder: {result.work_dir}")


@app.command()
def suggest_speakers(
    work_dir: Path = typer.Argument(
        ..., help="Draft directory containing script.json and cast.yaml."
    ),
    model: str = typer.Option(..., help="Exact name and tag of an installed local Ollama model."),
    limit: int = typer.Option(20, min=1, max=1000, help="Maximum low-confidence quotes to review."),
) -> None:
    """Propose cast overrides with local Ollama and print them for review."""
    import json

    from text.speaker_suggestions import suggest_speakers as suggest

    try:
        result = suggest(work_dir, model=model, limit=limit)
    except KeyboardInterrupt:
        typer.echo("Speaker suggestions cancelled.", err=True)
        raise typer.Exit(130) from None
    except (OSError, ValueError) as exc:
        typer.echo(f"Speaker suggestions unavailable: {exc}", err=True)
        raise typer.Exit(1) from None
    typer.echo(json.dumps(result, indent=2))


@app.command()
def build(
    ctx: typer.Context,
    book: Path = typer.Argument(
        ...,
        exists=True,
        dir_okay=False,
        readable=True,
        help="EPUB or PDF file to build from.",
    ),
    work_dir: Path = typer.Option(
        Path(".scribe"),
        "--work-dir",
        help="Work folder root; reads/writes <work-dir>/<book-id>/.",
    ),
    bundle_root: Path = typer.Option(Path("bundles"), "--bundle-root", hidden=True),
    out_dir: Path | None = typer.Option(
        None,
        "--out-dir",
        help="Bundle output dir (default bundles/<book-id>, "
        "bundles/<range-id> for --chapters/--pages).",
    ),
    models_dir: Path = typer.Option(
        Path("models"),
        "--models-dir",
        help="Directory holding kokoro-v1.0.onnx + voices-v1.0.bin.",
    ),
    review_speech: bool = typer.Option(
        False,
        "--review-speech",
        help="Hold export until flagged speech is reviewed.",
    ),
    strict: bool = typer.Option(
        False,
        "--strict",
        help="Abort the whole build on the first chapter error.",
    ),
    no_progress: bool = typer.Option(
        False,
        "--no-progress",
        help="Disable the rich progress bar.",
    ),
    engine: str = typer.Option(
        "auto",
        "--engine",
        help="Orchestration engine: auto (default: rust when the GPU has room for "
        "a worker, else python), python, or rust.",
    ),
    chapters: str | None = typer.Option(
        None,
        "--chapters",
        help="Chapter selection 1-based (e.g. --chapters 3-5,7); "
        "bundle lists only rendered chapters consecutively.",
    ),
    pages: str | None = typer.Option(
        None,
        "--pages",
        help="PDF page range (e.g. --pages 40-90); resolves to covering "
        "chapters via sentence page provenance (whole chapters render).",
    ),
    device: str = typer.Option(
        "auto",
        "--device",
        help="TTS device: auto (CUDA when onnxruntime reports it, else CPU), cpu, or cuda.",
    ),
    render_speed: str = typer.Option(
        "balanced",
        "--render-speed",
        help="How many chapters render at once: slow (1), balanced (4), "
        "fast (up to 8; the measured GPU knee). One render owns the machine. "
        "Rust sizes its own workers to VRAM; slow keeps the python render.",
    ),
    workers: int | None = typer.Option(
        None,
        "--workers",
        help="Override the worker count: chapter threads for python, Rust worker "
        "processes for rust (capped to free VRAM). Ignored when omitted.",
    ),
    plan: bool = typer.Option(
        False,
        "--plan",
        help="Dry run: print cached vs to-render counts plus a time "
        "estimate from recent RTF; render no audio.",
    ),
    mode: str = typer.Option(
        "throughput", "--mode", help="Chapter priority: listen, continue or throughput."
    ),
    position: int | None = typer.Option(
        None, "--position", help="Source chapter for continue mode."
    ),
    preview_dir: Path | None = typer.Option(None, "--preview-dir", hidden=True),
    events_jsonl: Path | None = typer.Option(
        None,
        "--events-jsonl",
        help="Append progress events as JSON lines "
        "({event, chapter, sid, cached, rendered, audio_ms, wall_s}) "
        "for detached-job tailing.",
    ),
    codec: str = typer.Option(
        "mp3",
        "--codec",
        help="mp3 (64 kbps) or opus (32 kbps Ogg, requires Player support for bundle 1.3). "
        "24 kbps Opus and 32 kbps AAC are benchmark only.",
    ),
    omit_source: bool = typer.Option(
        False,
        "--omit-source",
        help="Exclude the original EPUB or PDF. Requires bundle 1.3 support. "
        "Source verification and Original views will be unavailable.",
    ),
    backend_json: Path | None = typer.Option(None, "--backend-json", hidden=True),
    stop_file: Path | None = typer.Option(
        None,
        "--stop-file",
        help="Cross-process stop sentinel (UI4 pause): when the file exists, "
        "the build stops at the next sentence boundary (partial cleaned).",
    ),
    force_chapters: str | None = typer.Option(
        None,
        "--force-chapters",
        help="Comma list of chapters to re-render (bypass cache reads), "
        "e.g. --force-chapters 5,10.",
    ),
    emotion: str = typer.Option(
        "off",
        "--emotion",
        help="Emotion modulation: off, speed, or speed+gain.",
    ),
    worker_threads: int | None = typer.Option(
        None,
        "--worker-threads",
        help="Threads per Rust worker process, 1..8 (rust only; default 4).",
    ),
) -> dict | None:
    """Render audio chapter by chapter (resumable) and write the bundle."""
    from build import (
        BuildError,
        SpeechReviewRequired,
        format_plan,
        format_summary,
        plan_build,
        run_build,
        workers_for_speed,
    )
    from bundle.writer import BundleWriteError
    from draft import DraftError

    if codec not in ("mp3", "opus"):
        cli_render.fail(ctx, "build failed: --codec must be mp3 or opus")
    if codec == "opus" or omit_source:
        typer.echo("Warning: this export requires a Player that supports bundle 1.3.", err=True)
    if codec == "opus":
        typer.echo("Opus uses 32 kbps. 24 kbps Opus and 32 kbps AAC are benchmark only.", err=True)
    if omit_source:
        typer.echo("Warning: source verification and Original views will be unavailable.", err=True)

    # Resolved before the plan branch so a typo'd tier fails there too.
    try:
        tier_workers = workers_for_speed(render_speed)
    except BuildError as exc:
        cli_render.fail(ctx, f"build failed: {exc}")
    render_speed = render_speed.strip().lower()

    if engine not in ("auto", "python", "rust"):
        cli_render.fail(ctx, f"build failed: engine must be auto, python or rust (got {engine!r})")
    if worker_threads is not None and not 1 <= worker_threads <= 8:
        cli_render.fail(ctx, f"build failed: --worker-threads must be 1..8 (got {worker_threads})")
    if emotion not in ("off", "speed", "speed+gain"):
        cli_render.fail(
            ctx, f"build failed: emotion must be off, speed or speed+gain (got {emotion!r})",
        )
    if emotion == "speed+gain":
        # Task 6 (assembly gain) is deferred: per-voice peak leveling would
        # partly cancel it. Run speed-only and say so rather than silently
        # pretending gain happened.
        typer.echo("emotion: gain is not implemented yet; applying speed only.")
        emotion = "speed"
    from rust_engine import RenderBackend, find_orchestrator_binary, free_vram_mb, resolve_engine

    binary = find_orchestrator_binary()
    if engine == "rust" and binary is None:
        cli_render.fail(
            ctx, "build failed: --engine rust requires scribe-orchestrator binary. "
            "Set SCRIBE_ORCHESTRATOR or build with cargo in scribe-rs/.",
        )
    asked_threads = worker_threads
    asked_device = str(device).strip().lower()
    engine_auto = engine == "auto"
    if engine_auto and asked_device == "auto" and binary and render_speed != "slow":
        from device import resolve_device_providers

        if "CUDAExecutionProvider" not in resolve_device_providers("auto"):
            asked_device = "cpu"
    # Skip the nvidia-smi query when rust is already ruled out: python, or auto on cpu or slow.
    ruled_out = engine == "python" or (
        engine == "auto" and (asked_device == "cpu" or render_speed == "slow")
    )
    backend = resolve_engine(
        engine,
        asked_device,
        binary,
        None if ruled_out or binary is None else free_vram_mb(),
        workers,
        worker_threads,
        render_speed=render_speed,
        tier_workers=tier_workers,
    )
    engine, workers, worker_threads, reason = backend
    layout = f"{workers} workers x {worker_threads} threads" if engine == "rust" else render_speed
    typer.echo(f"engine: {engine} {layout} ({reason})")
    rust_workers = None
    if engine == "rust":
        # Rust sizes its own workers to VRAM; the Python stage keeps the --render-speed tier.
        rust_workers, workers = workers, tier_workers
    if engine == "python" and asked_threads not in (None, 1):
        typer.echo("--worker-threads applies to --engine rust only; ignored.")
    if engine == "rust":
        typer.echo(f"using Rust orchestrator: {binary}")
    if plan:
        try:
            preflight = plan_build(
                book,
                codec=codec,
                work_root=work_dir,
                chapters=chapters,
                pages=pages,
                models_dir=models_dir,
                device=device,
                force_chapters=force_chapters,
                emotion=emotion,
            )
        except (BuildError, DraftError, BundleWriteError, ValueError) as exc:
            cli_render.fail(ctx, f"build failed: {exc}")
        if ctx.obj == "json":
            return cli_render.plan_data(preflight)
        typer.echo(format_plan(preflight))
        return
    jsonl_writer = None
    try:
        if events_jsonl is not None:
            from progress import JsonlProgressWriter

            jsonl_writer = JsonlProgressWriter(events_jsonl)
        if backend_json is not None:
            from ui.jobs import _atomic_write_json

            _atomic_write_json(backend_json, backend._asdict())

        def report_progress(event: dict) -> None:
            if event["event"] == "rust_fallback":
                if backend_json is not None:
                    fallback = RenderBackend("python", workers, 1, event["reason"])
                    _atomic_write_json(backend_json, fallback._asdict())
            elif jsonl_writer is not None:
                if event["event"] == "build_done":
                    from folder_transfer import export_metadata

                    published = out_dir or bundle_root / event["bundle_id"]
                    event = {**event, "bundle_revision": export_metadata(published)["revision"]}
                jsonl_writer(event)

        result = run_build(
            book,
            codec=codec,
            omit_source=omit_source,
            work_root=work_dir,
            out_dir=out_dir,
            bundle_root=bundle_root,
            models_dir=models_dir,
            strict=strict,
            review_speech=review_speech,
            mode=mode,
            position=position,
            preview_dir=preview_dir,
            show_progress=not no_progress and ctx.obj != "json",
            chapters=chapters,
            pages=pages,
            device=device,
            workers=workers,
            rust_workers=rust_workers,
            engine_auto=engine_auto,
            worker_threads=worker_threads,
            progress_listener=report_progress if jsonl_writer or backend_json else None,
            stop_file=stop_file,
            force_chapters=force_chapters,
            orchestration=engine,
            emotion=emotion,
        )
    except SpeechReviewRequired as exc:
        if ctx.obj == "json":
            from cli_contract import Failure

            raise Failure("speech-review-required", str(exc), data={
                "source_book_id": exc.source_book_id, "bundle_id": exc.bundle_id,
                "selected_chapters": exc.selected, "pending": exc.pending,
            }) from exc
        typer.echo(str(exc), err=True)
        raise typer.Exit(code=3)
    except (BuildError, DraftError, BundleWriteError, ValueError) as exc:
        cli_render.fail(ctx, f"build failed: {exc}")
    finally:
        if jsonl_writer is not None:
            try:
                jsonl_writer.close()
            except Exception:
                pass
    if ctx.obj == "json":
        return cli_render.build_data(result)
    typer.echo(f"book id: {result.book_id}")
    typer.echo(f"title: {result.title}")
    if result.page_resolution:
        typer.echo(result.page_resolution)
    typer.echo(format_summary(result))


@app.command()
def inspect(
    ctx: typer.Context,
    bundle: Path = typer.Argument(
        ...,
        exists=True,
        file_okay=False,
        readable=True,
        help="Bundle directory to inspect.",
    ),
    speakers: bool = typer.Option(
        False,
        "--speakers",
        help="Per-speaker lines and spoken seconds (from timings), "
        "with low-confidence counts where present.",
    ),
) -> dict | None:
    """Print chapters, speakers and sample sentences of a bundle."""
    from bundle.inspect import InspectError, format_inspect, inspect_bundle

    try:
        result = inspect_bundle(bundle)
    except InspectError as exc:
        cli_render.fail(ctx, f"inspect failed: {exc}")
    if ctx.obj == "json":
        return cli_render.inspect_data(result, speakers)
    typer.echo(format_inspect(result, speakers_detail=speakers))


@app.command()
def validate(
    bundle: Path = typer.Argument(
        ...,
        exists=True,
        file_okay=False,
        readable=True,
        help="Bundle directory to validate.",
    ),
) -> None:
    """Run the spec's checks over a bundle (fails loudly, no traceback)."""
    from bundle.verdict import validate_and_record

    try:
        result = validate_and_record(bundle)
    except Exception as exc:  # noqa: BLE001 - validate must never traceback
        typer.echo(f"validate failed: {exc}", err=True)
        raise typer.Exit(code=1)
    if result.ok:
        typer.echo(f"valid: {bundle}")
        return
    for error in result.errors:
        typer.echo(f"error: {error}", err=True)
    raise typer.Exit(code=1)


@app.command()
def voices(
    sample: bool = typer.Option(
        False,
        "--sample",
        help="Render one WAV per voice into --out-dir (plus a voices.txt list).",
    ),
    out_dir: Path = typer.Option(
        Path("logs/voice-samples"),
        "--out-dir",
        help="Folder for audition WAVs (under logs/, never committed).",
    ),
    models_dir: Path = typer.Option(
        Path("models"),
        "--models-dir",
        help="Kokoro pair dir (piper/ pairs inside it for --engine piper).",
    ),
    speed: float = typer.Option(
        1.0,
        "--speed",
        help="Speech rate for the samples (the palette compares timbre).",
    ),
    voice: list[str] | None = typer.Option(
        None,
        "--voice",
        help="Render only this voice (repeatable for a subset; default all).",
    ),
    engine: str = typer.Option(
        "kokoro",
        "--engine",
        help="TTS engine to list or sample (kokoro or piper).",
    ),
) -> None:
    """List engine voices, or audition them all with --sample (MV0, SW3)."""
    from build import BuildError, create_engine
    from tts.voices import SAMPLE_TEXT, list_voices, sample_voices

    if speed <= 0:
        typer.echo(f"voices failed: --speed must be > 0 (got {speed})", err=True)
        raise typer.Exit(code=1)
    normalized_engine = str(engine or "").strip().lower()
    if normalized_engine not in ("kokoro", "piper"):
        typer.echo(
            f"voices failed: unknown engine {engine!r} (expected kokoro or piper)",
            err=True,
        )
        raise typer.Exit(code=1)
    try:
        if normalized_engine == "piper":
            from tts.piper import PiperEngine

            tts_engine = PiperEngine(models_dir)
        else:
            tts_engine = create_engine(models_dir)
    except (BuildError, ImportError, FileNotFoundError, OSError, ValueError) as exc:
        typer.echo(f"voices failed: {exc}", err=True)
        raise typer.Exit(code=1)
    wanted = [str(v) for v in (voice or []) if str(v).strip()] or None
    if not sample:
        names = list_voices(tts_engine)
        if wanted is not None:
            unknown = [v for v in wanted if v not in names]
            if unknown:
                typer.echo(f"voices failed: unknown voice(s): {', '.join(unknown)}.", err=True)
                raise typer.Exit(code=1)
            names = [v for v in names if v in set(wanted)]
        for name in names:
            typer.echo(name)
        return
    try:
        result = sample_voices(tts_engine, out_dir, text=SAMPLE_TEXT, speed=speed, voices=wanted)
    except ValueError as exc:
        typer.echo(f"voices failed: {exc}", err=True)
        raise typer.Exit(code=1)
    for name in result.voices:
        typer.echo(name)
    typer.echo(f"wrote {len(result.files)} WAVs to {result.out_dir}")


@app.command()
def export_ingest_fixtures(
    fixtures_dir: Path | None = typer.Option(
        None,
        "--fixtures-dir",
        help="spec/fixtures dir (default: <repo-root>/spec/fixtures).",
    ),
) -> None:
    """Export shared Slice 9 ingestion test data (dev only, IN2).

    Writes ``spec/fixtures/dialogue-cases.json`` plus
    ``spec/fixtures/ingest-parity/`` from the real pipeline. Deterministic:
    re-runs are byte-identical. Library logic lives in ``export_ingest``.
    """
    from export_ingest import ExportError, export_all

    try:
        written = export_all(fixtures_dir)
    except ExportError as exc:
        typer.echo(f"export-ingest-fixtures failed: {exc}", err=True)
        raise typer.Exit(code=1)
    for path in written:
        typer.echo(f"wrote {path}")


@app.command()
def export_render_fixtures(
    fixtures_dir: Path | None = typer.Option(
        None,
        "--fixtures-dir",
        help="spec/fixtures dir (default: <repo-root>/spec/fixtures).",
    ),
) -> None:
    """Generate the Slice 10 AAC/partial fixtures (dev only, RN1).

    Writes ``spec/fixtures/rendered-aac-golden/`` plus
    ``spec/fixtures/partial-aac-golden/`` with ffmpeg sine-tone M4A audio.
    Deterministic: re-runs are byte-identical (the export encodes twice
    and refuses on any difference). Library logic lives in
    ``export_render``.
    """
    from export_render import ExportRenderError, export_all

    try:
        written = export_all(fixtures_dir)
    except ExportRenderError as exc:
        typer.echo(f"export-render-fixtures failed: {exc}", err=True)
        raise typer.Exit(code=1)
    for path in written:
        typer.echo(f"wrote {path}")


@app.command()
def export_timing_vectors(
    fixtures_dir: Path | None = typer.Option(
        None,
        "--fixtures-dir",
        help="spec/fixtures dir (default: <repo-root>/spec/fixtures).",
    ),
) -> None:
    """Export shared Slice 10 assembly-timing vectors (dev only, RN2).

    Writes ``spec/fixtures/timing-vectors/`` from the real assembly
    plus resample code. Deterministic: re-runs are byte-identical.
    Library logic lives in ``export_timing``.
    """
    from export_timing import ExportTimingError, export_all

    try:
        written = export_all(fixtures_dir)
    except ExportTimingError as exc:
        typer.echo(f"export-timing-vectors failed: {exc}", err=True)
        raise typer.Exit(code=1)
    for path in written:
        typer.echo(f"wrote {path}")


@app.command()
def bench(
    devices: str = typer.Option(
        "cpu",
        "--devices",
        help="Comma list of devices to benchmark (cpu,cuda).",
    ),
    fixture: Path | None = typer.Option(
        None,
        "--fixture",
        help="Fixture EPUB/PDF to benchmark (default tests/fixtures/bench_chapter.epub).",
    ),
    work_root: Path = typer.Option(
        Path(".scribe"),
        "--work-root",
        help="Work folder root.",
    ),
    out_dir: Path | None = typer.Option(
        None,
        "--out-dir",
        help="Bundle output dir (default derived).",
    ),
    chapters: str | None = typer.Option(
        None,
        "--chapters",
        help="Chapter selection 1-based.",
    ),
    report: Path = typer.Option(
        Path("bench_report.json"),
        "--report",
        help="JSON report output path.",
    ),
) -> None:
    """Benchmark render throughput on the given device(s)."""
    dev_dir = Path(__file__).resolve().parent / "dev"
    if str(dev_dir) not in sys.path:
        sys.path.insert(0, str(dev_dir))
    import bench_render

    argv: list[str] = []
    if fixture is not None:
        argv.append(str(fixture))
    argv += ["--devices", devices, "--work-root", str(work_root), "--report", str(report)]
    if out_dir is not None:
        argv += ["--out-dir", str(out_dir)]
    if chapters is not None:
        argv += ["--chapters", chapters]
    try:
        bench_render.main(argv)
    except SystemExit as exc:
        code = exc.code if isinstance(exc.code, int) else 1
        raise typer.Exit(code=code)


@app.command()
def qc(
    bundle: Path = typer.Argument(
        ...,
        exists=True,
        file_okay=False,
        readable=True,
        help="Bundle directory to quality-check.",
    ),
    model: str = typer.Option(
        "tiny",
        "--model",
        help="Whisper model size: tiny or base.",
    ),
    threshold: float = typer.Option(
        0.15,
        "--threshold",
        help="WER threshold above which a chapter is flagged.",
    ),
    output: Path | None = typer.Option(
        None,
        "--output",
        "-o",
        help="Report output path (default: <bundle>/qc_report.json).",
    ),
) -> None:
    """Run Whisper-based quality control and write a JSON report (report-only)."""
    from qc import QCError, run_qc

    try:
        result = run_qc(bundle, model=model, threshold=threshold, output_path=output)
    except QCError as exc:
        typer.echo(f"qc failed: {exc}", err=True)
        raise typer.Exit(code=1)
    typer.echo(f"wrote {result.output_path}")
    s = result.report.get("summary", {})
    typer.echo(
        f"chapters: {s.get('chapters', 0)}  flagged: {s.get('flagged_chapters', 0)}  "
        f"mean WER: {s.get('mean_wer', 0.0):.3f}"
    )


@app.command()
def version() -> None:
    """Print the Scribe version."""
    typer.echo(__version__)


@app.command()
def ui(
    port: int = typer.Option(
        8137,
        "--port",
        help="Preferred port; the next free port is used when busy.",
    ),
    workspace: Path = typer.Option(
        Path("."),
        "--workspace",
        help="Workspace root; all file access stays inside it.",
    ),
    no_browser: bool = typer.Option(
        False,
        "--no-browser",
        help="Print the URL without opening a browser.",
    ),
) -> None:
    """Start the localhost web UI (thin operator over the library).

    Binds 127.0.0.1 only (there is deliberately no --host flag); FastAPI
    and uvicorn lazy-import here so the plain CLI install never needs the
    optional ``ui`` extra.
    """
    _require_ui_extra("ui")
    try:
        from ui.server import run_server
    except ImportError as exc:
        typer.echo(
            f"ui failed: scribe install broken: cannot import ui.server ({exc}); "
            "reinstall it with `uv sync --reinstall-package auloud-scribe` "
            "in scribe/, then re-run `scribe ui`.",
            err=True,
        )
        raise typer.Exit(code=1)
    try:
        run_server(workspace, port=port, open_browser=not no_browser)
    except ValueError as exc:
        typer.echo(f"ui failed: {exc}", err=True)
        raise typer.Exit(code=1)


@app.command()
def helper(
    workspace: Path = typer.Option(
        Path("."),
        "--workspace",
        help="Workspace root; all file access stays inside it.",
    ),
    log_dir: Path | None = typer.Option(
        None,
        "--log-dir",
        help="Folder for helper.log (default <workspace>/logs).",
    ),
    port: int = typer.Option(
        0,
        "--port",
        help="Port to serve (0 picks a free one and reports it).",
    ),
    parent_pid: int | None = typer.Option(
        None,
        "--parent-pid",
        help="Parent process id for the watchdog (omitted: no watchdog).",
    ),
    dev_origin: str | None = typer.Option(
        None,
        "--dev-origin",
        help="Dev only: one extra CORS origin, http://localhost:<port> or http://127.0.0.1:<port>.",
    ),
    gpu_overlay_dir: Path | None = typer.Option(
        None, "--gpu-overlay", help="Absolute directory for optional CUDA packages."
    ),
) -> None:
    """Start the headless helper for the v3 native app (HP1, no browser).

    The token comes from AULOUD_HELPER_TOKEN (never argv). Prints one
    ready JSON line, then serves on 127.0.0.1 until Ctrl-C or the parent
    disappears. Models follow the <workspace>/models convention.
    """
    _require_ui_extra("helper")
    if dev_origin is not None:
        from ui.security import parse_dev_origin

        try:
            parse_dev_origin(dev_origin)
        except ValueError as exc:
            raise typer.BadParameter(str(exc), param_hint="--dev-origin") from exc
    try:
        from ui.helper import HELPER_ENV_TOKEN, HelperError, run_helper
    except ImportError as exc:
        typer.echo(
            f"helper failed: scribe install broken: cannot import ui.helper ({exc}); "
            "reinstall it with `uv sync --reinstall-package auloud-scribe` "
            "in scribe/, then re-run the command.",
            err=True,
        )
        raise typer.Exit(code=1)
    try:
        run_helper(
            workspace=workspace,
            log_dir=log_dir,
            port=port,
            parent_pid=parent_pid,
            token=os.environ.get(HELPER_ENV_TOKEN),
            dev_origin=dev_origin,
            gpu_overlay_dir=gpu_overlay_dir,
        )
    except HelperError as exc:
        typer.echo(f"helper failed: {exc}", err=True)
        raise typer.Exit(code=1)


# Nested `export` subcommands (M4B, ...).
export_app = typer.Typer(help="Export a bundle to another format.")


def _run_export_m4b(
    bundle: Path,
    output: Path | None,
    title: str | None,
    author: str | None,
    narrator: str | None,
) -> None:
    from export.m4b import M4BError, export_m4b

    try:
        result = export_m4b(
            bundle,
            output=output,
            title=title,
            author=author,
            narrator=narrator,
        )
    except M4BError as exc:
        typer.echo(f"export m4b failed: {exc}", err=True)
        raise typer.Exit(code=1)
    typer.echo(f"wrote {result.path} ({result.chapter_count} chapters)")


@export_app.command("m4b")
def export_m4b_subcommand(
    bundle: Path = typer.Argument(
        ...,
        exists=True,
        file_okay=False,
        readable=True,
        help="Bundle directory to export.",
    ),
    output: Path | None = typer.Option(
        None,
        "--output",
        "-o",
        help="Output M4B path (default: <bundle>.m4b next to bundle).",
    ),
    title: str | None = typer.Option(None, "--title", help="Override title metadata."),
    author: str | None = typer.Option(None, "--author", help="Override author metadata."),
    narrator: str | None = typer.Option(None, "--narrator", help="Override narrator metadata."),
) -> None:
    """Export a bundle as an M4B audiobook with chapter markers."""
    _run_export_m4b(bundle, output, title, author, narrator)


def _run_export_audacity(bundle, output) -> None:
    from export.audacity import AudacityError, export_audacity

    try:
        result = export_audacity(bundle, output=output)
    except AudacityError as exc:
        typer.echo(f"export audacity failed: {exc}", err=True)
        raise typer.Exit(code=1)
    typer.echo(f"wrote {result.path}")


@export_app.command("audacity")
def export_audacity_subcommand(
    bundle: Path = typer.Argument(
        ..., exists=True, file_okay=False, readable=True, help="Bundle directory to export."
    ),
    output: Path | None = typer.Option(None, "--output", "-o", help="Output zip path."),
) -> None:
    """Export a bundle as Audacity project (zip)."""
    _run_export_audacity(bundle, output)


@app.command("export-audacity")
def export_audacity_top(
    bundle: Path = typer.Argument(
        ..., exists=True, file_okay=False, readable=True, help="Bundle directory to export."
    ),
    output: Path | None = typer.Option(None, "--output", "-o", help="Output zip path."),
) -> None:
    """Export a bundle as Audacity project (zip)."""
    _run_export_audacity(bundle, output)


@app.command("export-m4b")
def export_m4b_top(
    bundle: Path = typer.Argument(
        ...,
        exists=True,
        file_okay=False,
        readable=True,
        help="Bundle directory to export.",
    ),
    output: Path | None = typer.Option(
        None,
        "--output",
        "-o",
        help="Output M4B path (default: <bundle>.m4b next to bundle).",
    ),
    title: str | None = typer.Option(None, "--title", help="Override title metadata."),
    author: str | None = typer.Option(None, "--author", help="Override author metadata."),
    narrator: str | None = typer.Option(None, "--narrator", help="Override narrator metadata."),
) -> None:
    """Export a bundle as an M4B audiobook with chapter markers."""
    _run_export_m4b(bundle, output, title, author, narrator)


app.add_typer(export_app, name="export")


cache_app = typer.Typer(help="Inspect and prune sentence audio across books.")
app.add_typer(cache_app, name="cache")


def _cache_report(work_dir: Path, **options) -> None:
    from tts.cache_management import report

    try:
        typer.echo(report(work_dir, **options))
    except (OSError, ValueError) as exc:
        typer.echo(f"cache failed: {exc}", err=True)
        raise typer.Exit(code=1) from exc


@cache_app.command("stats")
def cache_stats(work_dir: Path = typer.Option(Path(".scribe"), "--work-dir")) -> None:
    """Show loose and packed cache counts, disk usage and locked books."""
    _cache_report(work_dir)


@cache_app.command("prune")
def cache_prune(
    work_dir: Path = typer.Option(Path(".scribe"), "--work-dir"),
    max_gb: float | None = typer.Option(
        None, "--max-gb", min=0, help="Workspace limit in GiB (SCRIBE_CACHE_MAX_GB or 5)."
    ),
    older_than_days: float | None = typer.Option(
        None,
        "--older-than-days",
        min=0,
        help="Remove all older entries, or only enough to meet an explicit limit.",
    ),
    dry_run: bool = typer.Option(False, "--dry-run", help="Estimate reclamation without writing."),
) -> None:
    """Remove oldest sentence audio first. Skip locked books."""
    _cache_report(
        work_dir, prune=True, max_gb=max_gb, older_than_days=older_than_days, dry_run=dry_run
    )


def main() -> None:
    args = sys.argv[1:]
    end = args.index("--") if "--" in args else len(args)
    if "--json" not in args[:end]:
        if args[:1] == ["send"]:
            from cli_contract import Failure
            from typer._click.exceptions import UsageError

            try:
                receipt = app(standalone_mode=False)
                if isinstance(receipt, dict):
                    typer.echo(f"Tablet delivery: {receipt['status']}")
                elif isinstance(receipt, int):
                    raise SystemExit(receipt)
            except UsageError:
                typer.echo("Invalid send arguments", err=True)
                raise SystemExit(2) from None
            except Failure as exc:
                typer.echo(str(exc), err=True)
                raise SystemExit(1) from None
            except Exception:
                typer.echo("Send failed", err=True)
                raise SystemExit(1) from None
        else:
            app()
        return

    from cli_contract import capabilities, run
    from cli_reports import register_reports

    args.remove("--json")
    machine = typer.Typer(add_completion=False, context_settings={"help_option_names": []})
    from cli_books import books, transfer
    from cli_cast import cast

    machine.add_typer(cast, name="cast")
    from cli_narration import narration, voices as voice_metadata

    machine.add_typer(narration, name="narration")
    machine.command("voices")(voice_metadata)
    machine.add_typer(books, name="books")
    machine.command()(transfer)
    machine.command()(send)
    machine.command()(capabilities)
    machine.command()(draft)
    machine.command()(build)
    machine.command()(inspect)
    machine.command()(cli_render.review)
    register_reports(machine)

    @machine.command("version")
    def json_version():
        return {"version": __version__}

    @machine.command("validate")
    def json_validate(bundle: Path = typer.Argument(..., exists=True, file_okay=False, readable=True)):
        from bundle.validate import validate_bundle
        from cli_contract import Failure

        result = validate_bundle(bundle)
        if not result.ok:
            raise Failure("invalid-bundle", "Bundle validation failed", errors=result.errors)
        return {"bundle": str(bundle)}

    @machine.command("doctor")
    def json_doctor(
        profile: DoctorProfile = typer.Option(DoctorProfile.full, "--for"),
        models_dir: Path = typer.Option(Path("models"), "--models-dir"),
    ):
        from cli_contract import Failure

        results = run_checks(models_dir, profile)
        data = {"profile": profile.value, "checks": [asdict(row) for row in results]}
        failed = [row.name for row in results if row.status == FAIL]
        if failed:
            rule = "model-missing" if "models" in failed else "prerequisite-missing"
            raise Failure(rule, "Failed checks: " + ", ".join(failed), data=data)
        return data

    raise SystemExit(run(machine, args))


if __name__ == "__main__":
    main()
