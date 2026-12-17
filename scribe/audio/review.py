"""Private speech findings, decisions and isolated replacement takes."""

from __future__ import annotations

import hashlib
import json
import re
import wave
from pathlib import Path

import numpy as np

from tts.base import SAMPLE_RATE
from tts.cache import cache_key, get_or_synth, sanitize_tts_text


def request_id(chapter, sentence, voice, version, pitch):
    key = cache_key(sentence.text, voice.voice, voice.speed, pitch, version)
    return hashlib.sha256(f"{chapter}:{sentence.sid}:{key}".encode()).hexdigest()


def preview_path(work: Path, identity: str) -> Path:
    if not re.fullmatch("[0-9a-f]{64}", identity):
        raise ValueError("Invalid speech finding")
    return work / "speech" / f"{identity}.wav"


def retry_dir(work: Path, request: str) -> Path:
    if not re.fullmatch("[0-9a-f]{64}", request):
        raise ValueError("Invalid speech request")
    return work / "speech" / "retry" / request


def alternate(text: str) -> list[str]:
    text = sanitize_tts_text(text).strip()
    breaks = [m.start() for m in re.finditer(r"(?<=[,;:])\s+", text)]
    if not breaks:
        breaks = [m.start() for m in re.finditer(r"\s+", text)]
    if not breaks:
        return [text]
    mid = min(breaks, key=lambda pos: abs(2 * pos - len(text)))
    return [text[:mid], text[mid:].strip()]


def replacement(folder, engine, text, voice, pitch, stats, timer):
    failed = folder / "failed"
    if failed.exists():
        raise ValueError("Speech retry already failed")
    try:
        chunks = [
            get_or_synth(
                engine, part, voice.voice, voice.speed, pitch, folder, stats=stats, timer=timer
            )
            for part in alternate(text)
        ]
        if any(not chunk.size for chunk in chunks):
            raise ValueError("Speech retry produced empty audio")
        return np.concatenate(chunks)
    except Exception:
        failed.touch()
        raise


def record(work, chapter, sentence, request, pcm, reasons, *, failure, retried):
    samples = (np.clip(pcm, -1, 1) * 32767).round().astype("<i2").tobytes()
    identity = hashlib.sha256(f"{request}:{retried}:{reasons}".encode() + samples).hexdigest()
    folder = work / "speech"
    folder.mkdir(exist_ok=True)
    clip = preview_path(work, identity)
    if not clip.exists():
        pending = clip.with_suffix(".tmp")
        with wave.open(str(pending), "wb") as stream:
            stream.setnchannels(1)
            stream.setsampwidth(2)
            stream.setframerate(SAMPLE_RATE)
            stream.writeframes(samples)
        pending.replace(clip)
    return dict(
        id=identity,
        request=request,
        chapter=chapter,
        sid=sentence.sid,
        text=sentence.text,
        reasons=reasons,
        failure=failure,
        retried=retried,
    )


def save(work: Path, chapters: dict[int, list]) -> None:
    rows = [row for index in sorted(chapters) for row in chapters[index]]
    report = work / "speech-review.json"
    tmp = report.with_suffix(".tmp")
    tmp.write_text(json.dumps(rows, ensure_ascii=False), encoding="utf-8")
    tmp.replace(report)


def findings(work: Path) -> list[dict]:
    try:
        rows = json.loads((work / "speech-review.json").read_bytes())
    except FileNotFoundError:
        return []
    return [
        row
        for row in rows
        if not preview_path(work, row["id"]).with_suffix(".accepted").exists()
        and (row["retried"] or not retry_dir(work, row["request"]).exists())
    ]


def lookup(work: Path, identity: str) -> dict:
    if re.fullmatch("[0-9a-f]{64}", identity):
        for row in findings(work):
            if row["id"] == identity:
                return row
    raise ValueError("This speech finding is no longer current")


def decide(work: Path, identity: str, action: str) -> None:
    from lock import acquire_work_lock

    with acquire_work_lock(work, cmd="speech review"):
        row = lookup(work, identity)
        if action == "accept":
            (work / "speech" / f"{identity}.accepted").touch()
        elif action == "retry" and not row["retried"]:
            retry_dir(work, row["request"]).mkdir(parents=True)
        else:
            raise ValueError("Choose accept or request one retry per sentence")
