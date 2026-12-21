# Auloud Scribe: turns ebooks into multi-voice audiobooks (PC tool).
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

"""HP1: headless helper entry point for the v3 native app (Slice 15).

The helper is the same FastAPI app as ``scribe ui`` with three differences:
the token is required on every request (not just state-changing ones), it
prints one ready line instead of opening a browser, and a watchdog exits it
when the parent process disappears. Detached build/draft jobs are separate
processes and are unaffected by helper exit. ``scribe ui`` behavior is
unchanged (it keeps the default token scope).
"""

from __future__ import annotations

import json
import logging
import socket
import threading
from collections.abc import Callable
from pathlib import Path
from typing import Any

from lock import _pid_alive
from ui.security import ALLOWED_ORIGINS, parse_dev_origin
from ui.server import BIND_HOST, MAX_PORT_OFFSET, acquire_ui_lock

#: Environment variable carrying the per-run token (never argv: visible).
HELPER_ENV_TOKEN = "AULOUD_HELPER_TOKEN"
#: Helper API version spoken here (Slice 16 pins the typed client to it).
HELPER_API_VERSION = 1
#: Token required on every request in helper mode (vs state-changing only).
ALL_METHODS = frozenset({"GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"})
#: Parent-liveness poll interval for the watchdog thread.
WATCHDOG_POLL_S = 5.0


class HelperError(ValueError):
    """Helper startup or runtime failure (clean, no traceback)."""


def format_ready(port: int, versions: dict[str, Any]) -> str:
    """The single ready line printed once the helper serves (JSON, one line)."""
    return json.dumps({"ready": True, "port": port, "versions": versions}, sort_keys=True)


def helper_versions() -> dict[str, Any]:
    """Version triple for the ready line (Scribe, spec, helper API)."""
    from bundle.validate import ALLOWED_SPEC_VERSIONS
    from cli import __version__ as scribe_version

    return {
        "scribe": scribe_version,
        "spec": list(ALLOWED_SPEC_VERSIONS),
        "api": HELPER_API_VERSION,
    }


def listen_socket(preferred: int) -> socket.socket:
    """Bind and listen on the serve port: 0 is OS-assigned, else the next free one up.

    Listening before the ready line lets a client that read it connect at once;
    uvicorn then serves on this same socket, so the port cannot be lost in between.
    """
    if not 0 <= preferred <= 65535:
        raise HelperError(f"{preferred}: bad-port: --port must be 0-65535")
    ports = [0] if preferred == 0 else range(preferred, min(preferred + MAX_PORT_OFFSET, 65536))
    for port in ports:
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            sock.bind((BIND_HOST, port))
        except OSError:
            sock.close()
            continue
        sock.listen()
        return sock
    raise HelperError(f"{preferred}: bad-port: no free port nearby")


def parent_gone(
    parent_pid: int,
    *,
    pid_alive_fn: Callable[[int], bool] | None = None,
    parent_started_at: str | float | None = None,
) -> bool:
    """True when the parent process id is dead (watchdog predicate)."""
    if isinstance(parent_pid, bool) or not isinstance(parent_pid, int) or parent_pid <= 0:
        raise HelperError(f"bad parent pid {parent_pid!r} (need a positive integer)")
    if pid_alive_fn is not None:
        alive = pid_alive_fn(parent_pid)
    else:
        alive = _pid_alive(parent_pid, started_at=parent_started_at)
    return not alive


def build_helper_app(
    workspace: Path | str,
    token: str,
    dev_origin: str | None = None,
    gpu_overlay_dir: Path | None = None,
) -> Any:
    """The UI app with token required on every request (helper mode)."""
    from ui.app import create_app

    if not token or not token.strip():
        raise HelperError("missing token: set AULOUD_HELPER_TOKEN (never empty)")
    origins = ALLOWED_ORIGINS | ({parse_dev_origin(dev_origin)} if dev_origin else set())
    return create_app(
        workspace,
        token=token,
        token_methods=ALL_METHODS,
        allowed_origins=frozenset(origins),
        gpu_overlay_dir=gpu_overlay_dir,
    )


def watchdog_once(
    server: Any,
    parent_pid: int,
    *,
    pid_alive_fn: Callable[[int], bool] | None = None,
    parent_started_at: str | float | None = None,
) -> bool:
    """One watchdog check: stop the server when the parent died (tested)."""
    if parent_gone(parent_pid, pid_alive_fn=pid_alive_fn, parent_started_at=parent_started_at):
        server.should_exit = True
        return True
    return False


def _watch_parent(
    server: Any,
    parent_pid: int,
    poll_s: float = WATCHDOG_POLL_S,
    pid_alive_fn: Callable[[int], bool] | None = None,
    parent_started_at: str | float | None = None,
) -> None:
    """Watchdog thread body: poll until the parent disappears, then stop."""
    import time

    while not watchdog_once(
        server, parent_pid, pid_alive_fn=pid_alive_fn, parent_started_at=parent_started_at
    ):
        time.sleep(poll_s)


def run_helper(
    *,
    workspace: Path | str,
    log_dir: Path | str | None,
    port: int,
    parent_pid: int | None,
    token: str | None,
    dev_origin: str | None = None,
    gpu_overlay_dir: Path | None = None,
    serve_fn: Callable[..., None] | None = None,
    watchdog_poll_s: float = WATCHDOG_POLL_S,
) -> None:
    """Serve the helper until Ctrl-C or the parent disappears (HP1).

    Models follow the existing convention (``<workspace>/models``, else
    ``models``); job history lives under the workspace; only the log
    folder is a separate argument. ``serve_fn`` injects the server runner
    (tests); production runs uvicorn with a watchdog thread when
    ``parent_pid`` is given.
    """
    folder = Path(workspace).resolve()
    folder.mkdir(parents=True, exist_ok=True)
    logs = Path(log_dir).resolve() if log_dir is not None else folder / "logs"
    logs.mkdir(parents=True, exist_ok=True)
    lock = acquire_ui_lock(folder, cmd="helper")
    handler = logging.FileHandler(logs / "helper.log", encoding="utf-8")
    logging.getLogger().addHandler(handler)
    sock: socket.socket | None = None
    try:
        if gpu_overlay_dir is None:
            app = build_helper_app(folder, token or "", dev_origin)
        else:
            try:
                app = build_helper_app(folder, token or "", dev_origin, gpu_overlay_dir)
            except ValueError as exc:
                raise HelperError(str(exc)) from exc
        sock = listen_socket(port)
        picked = int(sock.getsockname()[1])
        print(format_ready(picked, helper_versions()), flush=True)
        if serve_fn is not None:
            serve_fn(app, BIND_HOST, picked)
            return
        import uvicorn

        config = uvicorn.Config(app, host=BIND_HOST, port=picked, log_level="info")
        server = uvicorn.Server(config)
        watcher: threading.Thread | None = None
        if parent_pid is not None:
            # Identity anchor for the watchdog (pid reuse guard): captured
            # while the parent is known alive; None falls back to pid-only.
            from lock import _pid_start_time

            parent_started = _pid_start_time(parent_pid)
            watcher = threading.Thread(
                target=_watch_parent,
                args=(server, parent_pid, watchdog_poll_s),
                kwargs={"parent_started_at": parent_started},
                daemon=True,
            )
            watcher.start()
        server.run(sockets=[sock])
    finally:
        if sock is not None:
            sock.close()
        logging.getLogger().removeHandler(handler)
        handler.close()
        lock.release()
