"""Exercise book-local rules across overlapping ranges on a copy of the WP6 fixture."""

import argparse
import io
import json
from pathlib import Path
import shutil
import sys
import wave

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from audio.narration import Narration
from build import run_build
from bundle.validate import validate_bundle
from ui import narration, scene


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
    shutil.copyfile(old / "cast.yaml", work / "cast.yaml")
    script = json.loads((old / "script.json").read_bytes())
    for index, verb in [(207, "walked"), (215, "sat"), (225, "stood")]:
        block = script["chapters"][index - 1]["blocks"][1]
        line = block["sentences"][0]
        new = f"Eira {verb} beside the lake. "
        if "text" in block:
            block["text"] = block["text"].replace(line["text"], new, 1)
        line["text"] = new
    (work / "script.json").write_text(json.dumps(script), encoding="utf8")
    engine = scene.load_preview_engine("kokoro", src / "models")
    calls = []
    synth = engine.synth

    def record(text, voice, speed):
        calls.append(text)
        return synth(text, voice, speed)

    engine.synth = record
    scene.load_preview_engine = lambda name, models: engine

    def render(start):
        calls.clear()
        result = run_build(
            src / "book.epub",
            work_root=work.parent,
            bundle_root=dest / "bundles",
            chapters=f"{start}-{start + 19}",
            engine=engine,
            show_progress=False,
            models_dir=src / "models",
            device="cpu",
            review_speech=True,
        )
        assert validate_bundle(result.bundle_dir).ok
        manifest = json.loads((result.bundle_dir / "manifest.json").read_bytes())
        assert [c["source_index"] for c in manifest["chapters"]] == list(range(start, start + 20))
        print(json.dumps(dict(start=start, reused=result.skipped, calls=calls)), flush=True)
        return result

    render(201)
    settings = Narration.parse(dict(rules=[dict(match="Eira", say="Ay rah")]))
    counts = narration.matches(work, settings, dict(chapters="201-220"))
    assert counts["counts"] == [dict(inside=2, outside=1, other_chapters=[225])]
    narration.save(work, settings, Narration().revision())
    first = render(201)
    assert first.skipped == 18 and len(calls) == 2 and all(c.startswith("Ay rah") for c in calls)
    calls.clear()
    sizes = []
    speech = set()
    for profile in ("default", "natural", "dramatic", "fast"):
        tuning = Narration.parse(dict(settings.payload(), profile=profile))
        audio = narration.preview(
            src, work, tuning, dict(chapters="201-220", chapter=207, sid=1, count=3)
        )
        (dest / f"{profile}.wav").write_bytes(audio)
        with wave.open(io.BytesIO(audio), "rb") as stream:
            pcm = np.frombuffer(stream.readframes(stream.getnframes()), dtype="<i2")
            sizes.append(len(pcm))
            speech.add(pcm[pcm != 0].tobytes())
            assert 29000 < np.max(np.abs(pcm)) < 29400
    assert len(set(sizes)) == 4 and len(speech) == 1 and not calls
    print(json.dumps(dict(samples=sizes)), flush=True)
    second = render(211)
    assert second.skipped == 10
    assert [c.strip() for c in calls if "Ay rah" in c] == ["Ay rah stood beside the lake."]
    assert not any("Eira" in c for c in calls)
    assert validate_bundle(first.bundle_dir).ok
    for result, number in [(first, 15), (second, 5)]:
        text = json.loads((result.bundle_dir / f"text/ch{number:03}.json").read_bytes())
        assert text["blocks"][1]["sentences"][0]["text"].startswith("Eira ")


if __name__ == "__main__":
    main()
