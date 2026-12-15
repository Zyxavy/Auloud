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
    actual = read(job / "job.json")["state"]
    if actual in ("failed", "cancelled", "interrupted") or (actual == "done" and state != actual):
        raise RuntimeError(f"{job.name} reached {actual} while waiting for {state}")
    return actual == state


def measure(case, chapters, device, port, workspace, script, helper):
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
    bundle = workspace / "bundles" / script.parent.name
    env = dict(os.environ, PATH=str(helper / "ffmpeg") + os.pathsep + os.environ["PATH"])
    subprocess.run(
        [helper / "python/python.exe", "-m", "scribe", "validate", bundle],
        cwd=workspace,
        env=env,
        check=True,
        stdout=subprocess.DEVNULL,
    )
    times["end"] = perf_counter()
    info = read(bundle / "manifest.json")["chapters"]
    ids = [item["source_index"] for item in info]
    a, _, b = chapters.partition("-")
    if ids != list(range(int(a), int(b or a) + 1)):
        raise ValueError("Wrong range exported")
    result = dict(
        case=case,
        device=device,
        selected=ids,
        times=times,
        valid=True,
        audio_ms=sum(item["duration_ms"] for item in info),
        backend=read(job / "backend.json"),
        script_sha256=digest(script),
        job=job.name,
    )
    (workspace / f"{case}.json").write_text(json.dumps(result), encoding="utf-8")
    print("validated", round(times["end"] - start, 2), flush=True)


def series(args, script, device, trial, size):
    helper = args.app.parent / "helper"
    workspace = args.out / f"{trial}-{device}-{size}"
    workspace.mkdir()
    trace = workspace / "trace"
    trace.mkdir()
    shutil.copyfile(args.out / "book.epub", workspace / "book.epub")
    target = workspace / ".scribe" / script.parent.name
    shutil.copytree(script.parent, target)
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
            for case, selection in cases_for(size):
                measure(case, selection, device, port, workspace, target / script.name, helper)
        finally:
            if app.poll() is None:
                click(port, "", device, "quit")
            app.wait(timeout=30)
            if sampler.wait(timeout=15):
                raise RuntimeError("Memory sampler failed")


def cases_for(size):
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
    parser.add_argument("--devices", nargs="+", choices=["auto", "cpu"], default=["auto", "cpu"])
    parser.add_argument(
        "--sizes", nargs="+", choices=["1", "5", "20", "pause"], default=["1", "5", "20", "pause"]
    )
    args = parser.parse_args()
    if args.runs < 1:
        parser.error("--runs must be positive")
    args.out.mkdir(parents=True)
    helper = args.app.parent / "helper"
    manifest = read(helper / "helper-manifest.json")
    binary = helper / "scribe-orchestrator.exe"
    release = manifest["orchestrator"]
    if release["profile"] != "release" or digest(binary) != release["sha256"]:
        raise ValueError("Release orchestrator hash mismatch")
    script = prepare(args.out, helper / "python/python.exe")
    metadata = dict(
        orchestrator=manifest["orchestrator"],
        scribe=manifest["scribe"],
        app_sha256=digest(args.app),
        source_sha256=digest(args.out / "book.epub"),
        expected=[
            f"{trial}-{device}-{size}/{case}.json"
            for trial in range(1, args.runs + 1)
            for size in args.sizes
            for device in args.devices
            for case, _ in cases_for(size)
        ],
    )
    (args.out / "input.json").write_text(json.dumps(metadata), encoding="utf-8")
    for trial in range(1, args.runs + 1):
        for size in args.sizes:
            for device in args.devices:
                series(args, script, device, trial, size)


if __name__ == "__main__":
    main()
