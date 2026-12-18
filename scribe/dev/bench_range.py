"""Windows release desktop benchmark. See docs/perf/desktop-ranges.md."""

import argparse
import hashlib
import json
import os
import shutil
import socket
import subprocess
import sys
import time
from pathlib import Path
from time import perf_counter

HERE = Path(__file__).resolve().parent
DRIVER = HERE.parents[1] / "scribe-rs/scribe-app/scripts/bench-range.cjs"


def read(path):
    return json.loads(path.read_bytes())


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def prepare(root, python):
    sys.path[:0] = [str(HERE.parent), str(HERE.parent / "tests")]
    from test_build import _make_epub

    source = _make_epub(
        root / "book.epub", [f"Chapter {i}" for i in range(1, 232)], book_title="Range Benchmark"
    )
    subprocess.run([python, "-m", "scribe", "draft", source], cwd=root, check=True)
    return next((root / ".scribe").glob("*/script.json"))


def edit(script):
    data = read(script)
    block = data["chapters"][214]["blocks"][1]
    sentence = block["sentences"][0]
    sentence["text"] = "A silver owl lands beside the lake. "
    script.write_text(json.dumps(data), encoding="utf-8")


def uneven_dialogue(script):
    data = read(script)
    for i, chapter in enumerate(data["chapters"][200:206]):
        for block in chapter["blocks"]:
            for sentence in block.get("sentences", []):
                sid = sentence["sid"]
                if sid > 1:
                    sentence["text"] = (
                        f'"Please check cabin {100 * i + sid} '
                        'before we leave for the station," she said. '
                        if i % 2 == 0
                        else '"Yes." '
                    )
    script.write_text(json.dumps(data), encoding="utf-8")


def click(port, chapters, device, action, job=""):
    command = ["node", DRIVER, str(port), chapters, device, action, job]
    with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as driver:
        if action != "quit" and driver.stdout.readline().strip() != b"READY":
            raise RuntimeError(f"Desktop could not prepare {action}")
        start = perf_counter()
        driver.communicate(b"\n" if action != "quit" else None, timeout=90)
        if driver.returncode:
            raise RuntimeError(f"Desktop failed to {action}")
        return start


def wait_for(probe, timeout=900):
    deadline = perf_counter() + timeout
    while perf_counter() < deadline:
        if result := probe():
            return result
        time.sleep(0.05)
    raise TimeoutError("Desktop job timed out")


def reached(job, state):
    try:
        actual = read(job / "job.json")["state"]
    except PermissionError:
        return False
    if actual in ("failed", "cancelled", "interrupted") or (actual == "done" and state != actual):
        raise RuntimeError(f"{job.name} reached {actual} while waiting for {state}")
    return actual == state


def check_export(bundle, info, script):
    draft = read(script)["chapters"]
    boundaries = []
    digest = hashlib.sha256()
    for item in info:
        raw = (bundle / item["text"]).read_bytes()
        chapter = json.loads(raw)
        source = draft[item["source_index"] - 1]
        sentences = [s for b in chapter["blocks"] for s in b.get("sentences", [])]
        expected = [s for b in source["blocks"] for s in b.get("sentences", [])]
        for actual, original in zip(sentences, expected, strict=True):
            if (actual["sid"], actual["text"]) != (original["sid"], original["text"]):
                raise ValueError("Exported sentences differ from the selected script")
            boundaries.extend([actual["start_ms"], actual["end_ms"]])
        digest.update(raw)
    return digest.hexdigest(), boundaries


def decoded_levels(ffmpeg, path):
    import numpy as np

    raw = subprocess.check_output([ffmpeg, "-v", "error", "-i", path, "-f", "f32le", "-"])
    pcm = np.frombuffer(raw, dtype="<f4")
    peak = np.max(np.abs(pcm))
    rms = np.sqrt(np.mean(pcm * pcm, dtype=np.float64))
    if not (0 < rms <= peak < np.inf):
        raise ValueError("Invalid decoded chapter audio")
    return [round(float(20 * np.log10(level)), 4) for level in (peak, rms)]


def measure(case, chapters, device, port, workspace, script, helper, *, levels=False):
    print(workspace.name, case, chapters, flush=True)
    if case == "edit":
        edit(script)
    jobs = workspace / "jobs"
    before = set(jobs.glob("*/job.json"))
    start = click(port, chapters, device, "render")
    job = wait_for(lambda: next(iter(set(jobs.glob("*/job.json")) - before), None), 60).parent
    times = {"start": start}
    if case == "pause":
        wait_for(lambda: any((script.parent / "cache").glob("[!.]*.flac")), 120)
        times["pause"] = click(port, chapters, device, "pause", job.name)
        wait_for(lambda: reached(job, "paused"))
        times["paused"] = perf_counter()
        times["resume"] = click(port, chapters, device, "resume", job.name)
    wait_for(lambda: reached(job, "done"))
    times["export"] = perf_counter()
    from draft import book_id_for_range

    a, _, b = chapters.partition("-")
    selected = list(range(int(a), int(b or a) + 1))
    bundle_id = book_id_for_range(digest(workspace / "book.epub"), selected)
    bundle = workspace / "bundles" / bundle_id
    env = dict(os.environ, PATH=str(helper / "ffmpeg") + os.pathsep + os.environ["PATH"])
    subprocess.run(
        [helper / "python/python.exe", "-m", "scribe", "validate", bundle],
        cwd=workspace,
        env=env,
        check=True,
        stdout=subprocess.DEVNULL,
    )
    times["end"] = perf_counter()
    exported = read(bundle / "manifest.json")
    info = exported["chapters"]
    ids = [item["source_index"] for item in info]
    if (
        ids != selected
        or exported["id"] != bundle_id
        or [item["index"] for item in info] != list(range(1, len(ids) + 1))
    ):
        raise ValueError("Wrong range exported")
    timing, boundaries = check_export(bundle, info, script)
    result = dict(
        case=case,
        device=device,
        selected=ids,
        bundle_id=bundle_id,
        times=times,
        valid=True,
        text_timing_sha256=timing,
        boundaries_ms=boundaries,
        audio_ms=sum(item["duration_ms"] for item in info),
        backend=read(job / "backend.json"),
        script_sha256=digest(script),
        job=job.name,
    )
    if device == "auto" and result["backend"]["engine"] != "rust":
        raise ValueError(f"GPU trial used another backend: {result['backend']}")
    if levels:
        result["peak_rms_dbfs"] = [
            decoded_levels(helper / "ffmpeg/ffmpeg.exe", bundle / item["audio"]) for item in info
        ]
    if device == "auto" and case != "warm":
        manifest = read(script.parent / "build_manifest.json")
        results = read(script.parent / "build_results.json")
        expected = [(c["index"], [s["sid"] for s in c["sentences"]]) for c in manifest["chapters"]]
        actual = [(c["index"], [s["index"] for s in c["results"]]) for c in results["chapters"]]
        if actual != expected or manifest["batch_size"] != 32:
            raise ValueError("Unexpected worker results or frame size")
        keys = [r["cache_key"] for c in results["chapters"] for r in c["results"]]
        if len(set(keys)) != len(keys):
            raise ValueError("Duplicate speech requests reached the workers")
        result["requests"] = len(keys)
        result["dispatched"] = [index for index, _ in actual]
    (workspace / f"{case}.json").write_text(json.dumps(result), encoding="utf-8")
    print("validated", round(times["end"] - start, 2), flush=True)


def series(args, script, device, trial, size, dispatch=None, pipeline=None):
    helper = args.app.parent / "helper"
    workspace = args.out / f"{trial}-{device}-{size}"
    workspace.mkdir()
    trace = workspace / "trace"
    trace.mkdir()
    shutil.copyfile(args.out / "book.epub", workspace / "book.epub")
    target = workspace / ".scribe" / script.parent.name
    shutil.copytree(script.parent, target)
    if size == "dialogue":
        uneven_dialogue(target / script.name)
    models = workspace / "models"
    models.mkdir()
    for name in ["kokoro-v1.0.onnx", "voices-v1.0.bin"]:
        shutil.copyfile(args.models / name, models / name)
    settings = workspace / "roaming/Auloud/scribe-ui.settings"
    settings.parent.mkdir(parents=True)
    settings.write_text(
        f"version=1\nworkspace={workspace}\ndevice=auto\nhelper_path=\n", encoding="utf-8"
    )
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    win = os.environ["SystemRoot"]
    env = dict(
        os.environ,
        APPDATA=str(settings.parent.parent),
        LOCALAPPDATA=str(args.local if device == "auto" else workspace / "local"),
        PATH=win + "\\System32;" + win,
        SCRIBE_RANGE_TRACE=str(trace),
        WEBVIEW2_USER_DATA_FOLDER=str(workspace / "webview"),
        WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS=f"--remote-debugging-port={port} --disable-gpu",
    )
    for key in ("PYTHONPATH", "SCRIBE_ORCHESTRATOR", "PYTHONHOME"):
        env.pop(key, None)
    if dispatch:
        env["SCRIBE_DISPATCH"] = dispatch
    if pipeline:
        env["SCRIBE_DISPATCH"] = "fixed"
        env["SCRIBE_PIPELINE"] = pipeline
    with (workspace / "desktop.log").open("w") as log:
        app = subprocess.Popen(
            [args.app], cwd=args.app.parent, env=env, stdout=log, stderr=subprocess.STDOUT
        )
        sampler = subprocess.Popen(
            [
                "powershell.exe",
                "-NoProfile",
                "-ExecutionPolicy",
                "Bypass",
                "-File",
                HERE / "sample-range.ps1",
                str(app.pid),
                args.app.parent,
                workspace / "samples.csv",
            ]
        )
        try:
            wait_for(lambda: (workspace / "samples.csv").exists(), timeout=30)
            previous = {}
            for case, selection in cases_for(size):
                measure(
                    case,
                    selection,
                    device,
                    port,
                    workspace,
                    target / script.name,
                    helper,
                    levels=bool(pipeline),
                )
                for path, sha in previous.items():
                    if digest(path) != sha:
                        raise ValueError("Earlier range changed during another export")
                if case == "warm" and size == "20":
                    previous = {
                        p: digest(p) for p in (workspace / "bundles").rglob("*") if p.is_file()
                    }
        finally:
            if app.poll() is None:
                click(port, "", device, "quit")
            app.wait(timeout=30)
            if sampler.wait(timeout=15):
                raise RuntimeError("Memory sampler failed")


def cases_for(size):
    if size == "range":
        return [("cold", "201-220")]
    if size == "dialogue":
        return [("cold", "201-206")]
    if size == "pause":
        return [("pause", "201-220")]
    chapters = {"1": "201", "5": "201-205", "20": "201-220"}[size]
    cases = [("cold", chapters), ("warm", chapters)]
    if size == "20":
        cases.extend([("overlap", "211-230"), ("edit", "211-230")])
    return cases


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("app", "models", "local", "out"):
        parser.add_argument("--" + key, type=lambda p: Path(p).resolve(), required=True)
    parser.add_argument("--runs", type=int, default=3)
    comparison = parser.add_mutually_exclusive_group()
    comparison.add_argument("--compare-dispatch", action="store_true")
    comparison.add_argument(
        "--compare-pipeline",
        action="store_true",
        help="Alternate sequential and overlapping cold GPU renders of 201-220",
    )
    parser.add_argument("--devices", nargs="+", choices=["auto", "cpu"], default=["auto", "cpu"])
    parser.add_argument(
        "--sizes",
        nargs="+",
        choices=["1", "5", "20", "pause", "dialogue"],
        default=["1", "5", "20", "pause"],
    )
    args = parser.parse_args()
    if args.runs < 1:
        parser.error("--runs must be positive")
    if args.compare_dispatch and args.devices != ["auto"]:
        parser.error("--compare-dispatch requires --devices auto")
    if args.compare_pipeline:
        args.devices = ["auto"]
        args.sizes = ["range"]
    args.out.mkdir(parents=True)
    helper = args.app.parent / "helper"
    manifest = read(helper / "helper-manifest.json")
    binary = helper / "scribe-orchestrator.exe"
    release = manifest["orchestrator"]
    if release["profile"] != "release" or digest(binary) != release["sha256"]:
        raise ValueError("Release orchestrator hash mismatch")
    script = prepare(args.out, helper / "python/python.exe")
    modes = ["fixed", "shared"] if args.compare_dispatch else [None]
    if args.compare_pipeline:
        modes = ["sequential", "overlap"]
    trials = list(enumerate(modes * args.runs, 1))
    metadata = dict(
        dispatch={trial: mode for trial, mode in trials if args.compare_dispatch},
        pipeline={trial: mode for trial, mode in trials if args.compare_pipeline},
        orchestrator=manifest["orchestrator"],
        scribe=manifest["scribe"],
        app_sha256=digest(args.app),
        source_sha256=digest(args.out / "book.epub"),
        expected=[
            f"{trial}-{device}-{size}/{case}.json"
            for trial, _ in trials
            for size in args.sizes
            for device in args.devices
            for case, _ in cases_for(size)
        ],
    )
    (args.out / "input.json").write_text(json.dumps(metadata), encoding="utf-8")
    for trial, mode in trials:
        for size in args.sizes:
            for device in args.devices:
                if args.compare_pipeline:
                    series(args, script, device, trial, size, pipeline=mode)
                else:
                    series(args, script, device, trial, size, mode)


if __name__ == "__main__":
    main()
