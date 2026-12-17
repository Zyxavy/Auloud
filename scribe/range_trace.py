"""Opt-in desktop benchmark events. Windows perf_counter shares a clock across processes."""

import json
import os
import threading
import time
from contextlib import contextmanager, nullcontext
from pathlib import Path

_lock = threading.Lock()
_stream = None


def enabled() -> bool:
    return bool(os.environ.get("SCRIBE_RANGE_TRACE"))


def _write(name, start, end, fields):
    global _stream
    if any(type(value) not in (int, float, bool) for value in fields.values()):
        raise TypeError("Trace fields must be numeric")
    row = dict(name=name, start=start, end=end, thread=threading.get_ident(), **fields)
    path = Path(os.environ["SCRIBE_RANGE_TRACE"]) / f"{os.getpid()}.jsonl"
    with _lock:
        if _stream is None or _stream.name != str(path):
            if _stream is not None:
                _stream.close()
            _stream = path.open("a", encoding="utf-8", buffering=1)
        _stream.write(json.dumps(row) + "\n")


def event(name: str, **fields) -> None:
    if enabled():
        now = time.perf_counter()
        _write(name, now, now, fields)


@contextmanager
def _timed(name, fields):
    start = time.perf_counter()
    try:
        yield
    finally:
        _write(name, start, time.perf_counter(), fields)


def span(name: str, **fields):
    return _timed(name, fields) if enabled() else nullcontext()
