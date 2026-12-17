"""Per-job playback order and private chapter availability."""

import hashlib
import json
import threading
from pathlib import Path


def playback_order(selected: list[int], mode: str, position: int | None) -> list[int]:
    if mode not in ("listen", "continue", "throughput"):
        raise ValueError("build: bad-request: unknown listening mode")
    if position is not None and type(position) is not int:
        raise ValueError("build: bad-request: position must be a source chapter number")
    if mode == "continue" and position in selected:
        start = selected.index(position)
        return selected[start:] + selected[:start]
    return selected


def revision(work: Path) -> list:
    script = (work / "script.json").stat()
    tuning = work / "narration.json"
    return [
        script.st_mtime_ns,
        script.st_size,
        hashlib.sha256(tuning.read_bytes()).hexdigest() if tuning.exists() else None,
        hashlib.sha256((work / "cast.yaml").read_bytes()).hexdigest(),
    ]


class Playback:
    """The first line fixes the selection. Workers append only state changes."""

    def __init__(self, folder: Path | None, work: Path, order: list[int], width: int):
        self.path = folder / "playback.jsonl" if folder else None
        self.lock = threading.Lock()
        if self.path:
            folder.mkdir(parents=True, exist_ok=True)
            header = dict(order=order, width=width, revision=revision(work))
            tmp = self.path.with_suffix(".tmp")
            tmp.write_bytes(json.dumps(header).encode() + b"\n")
            tmp.replace(self.path)

    def mark(self, index: int, state: str, digest: str | None = None):
        if self.path:
            line = json.dumps([index, state, digest]).encode() + b"\n"
            with self.lock, self.path.open("ab") as out:
                out.write(line)
