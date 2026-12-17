"""Inject one private speech defect into a copy of a WP6 desktop workspace."""

import argparse
import hashlib
import json
import os
import shutil
import sys
from pathlib import Path
from time import perf_counter

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from audio import review
from build import SpeechReviewRequired, run_build
from bundle.validate import validate_bundle
from bundle.writer import VOICE_PITCH
from tts.cache import _store_cached, cache_key, cache_path
from tts.kokoro import DeferredKokoro


def hashes(work):
    return {
        file.name: hashlib.sha256(file.read_bytes()).hexdigest()
        for file in (work / "render").glob("*/*")
        if file.is_file()
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("workspace", type=Path)
    parser.add_argument("out", type=Path)
    args = parser.parse_args()
    src = args.workspace.resolve()
    dest = args.out.resolve()
    dest.mkdir(parents=True)
    old = next((src / ".scribe").glob("*/script.json")).parent
    work = dest / ".scribe" / old.name
    shutil.copytree(old / "cache", work / "cache")
    for name in ["script.json", "cast.yaml"]:
        shutil.copyfile(old / name, work / name)
    models = src / "models"
    version = DeferredKokoro(models, lambda: None).engine_version
    path = cache_path(work / "cache", cache_key("Chapter 207", "am_onyx", 1, VOICE_PITCH, version))
    if not path.is_file():
        raise ValueError("Expected the WP6 am_onyx chapter 207 cache entry")
    _store_cached(path, np.zeros(24000, dtype=np.float32), 24000)
    os.environ["SCRIBE_RANGE_TRACE"] = str(dest)
    trace = dest / f"{os.getpid()}.jsonl"
    options = dict(
        work_root=work.parent,
        bundle_root=dest / "bundles",
        chapters="201-220",
        device="cpu",
        models_dir=models,
        review_speech=True,
        show_progress=False,
    )
    start = perf_counter()
    try:
        run_build(src / "book.epub", **options)
    except SpeechReviewRequired:
        pass
    else:
        raise ValueError("Silent take escaped review")
    elapsed = perf_counter() - start
    (finding,) = review.findings(work)
    assert (finding["chapter"], finding["sid"]) == (207, 1) and "silence" in finding["reasons"]
    assert not (dest / "bundles").exists()
    rows = [json.loads(line) for line in trace.read_bytes().splitlines()]
    spans = [r for r in rows if r["name"] == "speech_check"]
    assert len(spans) == 520 and not any(r["name"] == "synthesis" for r in rows)
    before = hashes(work)
    review.decide(work, finding["id"], "retry")
    result = run_build(src / "book.epub", **options)
    after = hashes(work)
    changed = sorted(name for name in before if after[name] != before[name])
    assert changed == ["ch207.json", "ch207.mp3"]
    assert result.skipped == 19 and result.rendered == 1 and result.cache_misses == 2
    assert validate_bundle(result.bundle_dir).ok
    manifest = json.loads((result.bundle_dir / "manifest.json").read_bytes())
    selected = list(range(201, 221))
    assert [c["source_index"] for c in manifest["chapters"]] == selected
    rows = [json.loads(line) for line in trace.read_bytes().splitlines()]
    assert all(r["chapter"] in selected for r in rows if "chapter" in r)
    print(
        json.dumps(
            dict(
                checked=len(spans),
                inspection_s=sum(r["end"] - r["start"] for r in spans),
                before_export_s=elapsed,
                changed=changed,
                reused=result.skipped,
                calls=result.cache_misses,
                valid=True,
            )
        )
    )


if __name__ == "__main__":
    main()
