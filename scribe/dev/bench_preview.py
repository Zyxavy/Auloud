"""Compare a scoped scene engine with a retained engine in separate Windows processes."""

import argparse
import gc
import json
import sys
import weakref
from functools import cache
from pathlib import Path
from tempfile import TemporaryDirectory
from time import perf_counter
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from bundle.models import Block, ChapterFile, Sentence
from text.cast import ResolvedVoice
from tts.kokoro import DeferredKokoro
from ui import scene
from worker import _rss_mb


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("models", type=Path)
    parser.add_argument("--retain", action="store_true")
    args = parser.parse_args()
    factory = scene.load_preview_engine
    engines = weakref.WeakSet()

    def load(name, models):
        engine = factory(name, models)
        engines.add(engine)
        return engine

    synth = DeferredKokoro.synth
    calls = 0

    def counted(*args, **kwargs):
        nonlocal calls
        calls += 1
        return synth(*args, **kwargs)

    retained = cache(load)
    with (
        TemporaryDirectory() as folder,
        patch.object(scene, "load_preview_engine", retained if args.retain else load),
        patch.object(DeferredKokoro, "synth", counted),
    ):
        for number in range(1, 6):
            line = Sentence(1, "narrator", f"The train leaves from platform {number}.")
            chapter = ChapterFile("1.2", 1, "Station", blocks=[Block(1, "para", sentences=[line])])
            clip = scene.Scene(chapter, {1: ResolvedVoice("narrator", "af_heart", 1.0)}, {})
            for state in ("new", "repeat"):
                calls = 0
                start = perf_counter()
                audio = scene.render_wav(clip, args.models, Path(folder))
                elapsed = perf_counter() - start
                if len(audio) <= 44 or not audio.startswith(b"RIFF"):
                    raise ValueError("Missing preview audio")
                if calls != int(state == "new"):
                    raise RuntimeError("Unexpected synthesis count")
                gc.collect()
                if len(engines) != int(args.retain):
                    raise RuntimeError("Unexpected live engine count")
                print(
                    json.dumps(
                        dict(
                            retain=args.retain,
                            trial=number,
                            state=state,
                            seconds=elapsed,
                            idle_mib=_rss_mb(),
                            engines=len(engines),
                            synth_calls=calls,
                            wav_bytes=len(audio),
                        )
                    ),
                    flush=True,
                )
        retained.cache_clear()
        gc.collect()
        if engines:
            raise RuntimeError("Preview engine survived cleanup")


if __name__ == "__main__":
    main()
