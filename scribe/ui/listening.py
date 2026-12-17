"""Read only validated source chapters belonging to this job."""

import hashlib
import json
from pathlib import Path

from audio.listening import revision


def _snapshot(folder: Path, work: Path):
    try:
        lines = (folder / "playback.jsonl").read_bytes().split(b"\n")
        header = json.loads(lines[0])
        if header["revision"] != revision(work):
            return {}, 0
        states = dict.fromkeys(header["order"], ("pending", None))
        for line in lines[1:-1]:
            index, state, digest = json.loads(line)
            if index in states:
                states[index] = state, digest
        return states, header["width"]
    except (OSError, ValueError, KeyError, TypeError):
        return {}, 0


def chapters(folder: Path, work: Path) -> list[dict]:
    states, _ = _snapshot(folder, work)
    return [dict(chapter=index, state=state) for index, (state, _) in states.items()]


def listen(folder: Path, work: Path, index: int) -> bytes:
    states, width = _snapshot(folder, work)
    state, digest = states.get(index, (None, None))
    if state != "ready" or width not in (3, 4):
        raise ValueError("Chapter is not ready for playback")
    stem = f"ch{index:0{width}d}"
    try:
        data = (work / "render" / "audio" / f"{stem}.mp3").read_bytes()
        if hashlib.sha256(data).hexdigest() == digest and _snapshot(folder, work)[0].get(index) == (
            state,
            digest,
        ):
            return data
    except OSError:
        pass
    raise ValueError("Chapter audio has changed. Render it again.")
