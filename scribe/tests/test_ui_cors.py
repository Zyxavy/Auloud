# Auloud Scribe — turns ebooks into multi-voice audiobooks (PC tool).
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

"""TS1b: CORS for the Tauri app origin (docs/api.md section 1)."""

from __future__ import annotations

from pathlib import Path

import pytest
from typer.testing import CliRunner

import cli

pytest.importorskip("fastapi")
pytest.importorskip("httpx")
from fastapi.testclient import TestClient  # noqa: E402

from ui.helper import build_helper_app  # noqa: E402

ORIGINS = ["http://tauri.localhost", "tauri://localhost"]
TOKEN = {"X-Auloud-Token": "tok"}
PREFLIGHT = {"Access-Control-Request-Method": "POST"}


def _client(tmp_path: Path, **kwargs) -> TestClient:
    app = build_helper_app(tmp_path, "tok", **kwargs)
    return TestClient(app, base_url="http://127.0.0.1:8137")


def _assert_no_credentials(resp) -> None:
    assert "access-control-allow-credentials" not in resp.headers


@pytest.mark.parametrize("origin", ORIGINS)
def test_preflight_allowed_origin_no_token(tmp_path: Path, origin: str) -> None:
    resp = _client(tmp_path).options(
        "/api/books", headers={"Origin": origin, **PREFLIGHT}
    )
    assert resp.status_code == 204
    assert resp.headers["access-control-allow-origin"] == origin
    assert resp.headers["access-control-allow-methods"] == "GET, POST, PUT, PATCH, DELETE"
    assert (
        resp.headers["access-control-allow-headers"]
        == "X-Auloud-Token, Content-Type, Last-Event-ID"
    )
    assert resp.headers["access-control-max-age"] == "600"
    assert resp.headers["vary"] == "Origin"
    _assert_no_credentials(resp)


def test_preflight_disallowed_origin_is_403(tmp_path: Path) -> None:
    resp = _client(tmp_path).options(
        "/api/books", headers={"Origin": "http://evil.example", **PREFLIGHT}
    )
    assert resp.status_code == 403
    assert resp.json() == {"detail": "forbidden"}
    assert "access-control-allow-origin" not in resp.headers
    _assert_no_credentials(resp)


def test_preflight_bad_host_is_421_first(tmp_path: Path) -> None:
    resp = _client(tmp_path).options(
        "/api/books",
        headers={"Origin": ORIGINS[0], "Host": "evil.example", **PREFLIGHT},
    )
    assert resp.status_code == 421
    assert resp.json() == {"detail": "misdirected host"}
    assert "access-control-allow-origin" not in resp.headers


@pytest.mark.parametrize("origin", ORIGINS)
def test_actual_request_and_error_carry_cors(tmp_path: Path, origin: str) -> None:
    client = _client(tmp_path)
    ok = client.get("/api/health", headers={"Origin": origin, **TOKEN})
    assert ok.status_code == 200
    err = client.get("/api/books/nope", headers={"Origin": origin, **TOKEN})
    assert err.status_code == 404
    forbidden = client.get("/api/books", headers={"Origin": origin})  # no token
    assert forbidden.status_code == 403
    for resp in (ok, err, forbidden):
        assert resp.headers["access-control-allow-origin"] == origin
        assert resp.headers["vary"] == "Origin"
        _assert_no_credentials(resp)


def test_unhandled_500_carries_cors(tmp_path: Path) -> None:
    app = build_helper_app(tmp_path, "tok")

    @app.get("/api/boom")
    async def _boom() -> None:
        raise RuntimeError("boom")

    client = TestClient(app, base_url="http://127.0.0.1:8137", raise_server_exceptions=False)
    resp = client.get("/api/boom", headers={"Origin": ORIGINS[0], **TOKEN})
    assert resp.status_code == 500
    assert resp.headers["access-control-allow-origin"] == ORIGINS[0]
    assert resp.headers["vary"] == "Origin"
    _assert_no_credentials(resp)
    plain = client.get("/api/boom", headers=TOKEN)
    assert plain.status_code == 500
    assert "access-control-allow-origin" not in plain.headers


def test_legacy_ui_mode_has_no_cors(tmp_path: Path) -> None:
    """`scribe ui` serves the token in GET /; no origin may read it."""
    from ui.app import create_app

    client = TestClient(create_app(tmp_path, token="SECRET"), base_url="http://127.0.0.1:8137")
    for origin in ORIGINS:
        page = client.get("/", headers={"Origin": origin})
        assert page.status_code == 200
        assert not [h for h in page.headers if h.lower().startswith("access-control-")]
        pre = client.options("/api/books", headers={"Origin": origin, **PREFLIGHT})
        assert pre.status_code != 204
        assert "access-control-allow-origin" not in pre.headers


def test_no_origin_means_no_cors_headers(tmp_path: Path) -> None:
    client = _client(tmp_path)
    ok = client.get("/api/health", headers=TOKEN)
    assert ok.status_code == 200
    denied = client.get("/api/health")
    assert denied.status_code == 403
    for resp in (ok, denied):
        assert not [h for h in resp.headers if h.lower().startswith("access-control-")]
        assert "vary" not in resp.headers


def test_disallowed_origin_actual_request_unchanged(tmp_path: Path) -> None:
    client = _client(tmp_path)
    evil = {"Origin": "http://evil.example"}
    ok = client.get("/api/health", headers={**evil, **TOKEN})
    assert ok.status_code == 200
    denied = client.get("/api/health", headers=evil)
    assert denied.status_code == 403
    for resp in (ok, denied):
        assert "access-control-allow-origin" not in resp.headers


def test_options_without_request_method_is_not_a_preflight(tmp_path: Path) -> None:
    resp = _client(tmp_path).options("/api/books", headers={"Origin": ORIGINS[0]})
    assert resp.status_code == 403  # token rule applies (all methods guarded)


def test_dev_origin_is_allowed(tmp_path: Path) -> None:
    client = _client(tmp_path, dev_origin="http://localhost:5173")
    resp = client.options(
        "/api/books", headers={"Origin": "http://localhost:5173", **PREFLIGHT}
    )
    assert resp.status_code == 204
    assert resp.headers["access-control-allow-origin"] == "http://localhost:5173"
    other = client.options(
        "/api/books", headers={"Origin": "http://localhost:5174", **PREFLIGHT}
    )
    assert other.status_code == 403


def test_dev_origin_off_by_default(tmp_path: Path) -> None:
    resp = _client(tmp_path).options(
        "/api/books", headers={"Origin": "http://localhost:5173", **PREFLIGHT}
    )
    assert resp.status_code == 403


def _run_cli(monkeypatch, tmp_path: Path, origin: str):
    seen: dict = {}
    import ui.helper as helper_mod

    monkeypatch.setattr(helper_mod, "run_helper", lambda **kw: seen.update(kw))
    result = CliRunner().invoke(
        cli.app, ["helper", "--workspace", str(tmp_path), "--dev-origin", origin]
    )
    return result, seen


def test_cli_dev_origin_accepted(monkeypatch, tmp_path: Path) -> None:
    for origin in ("http://localhost:5173", "http://127.0.0.1:5173"):
        result, seen = _run_cli(monkeypatch, tmp_path, origin)
        assert result.exit_code == 0, result.output
        assert seen["dev_origin"] == origin


@pytest.mark.parametrize(
    "origin",
    [
        "http://example.com",
        "https://localhost:5173",
        "http://localhost",
        "http://localhost:5173/",
        "http://localhost:99999",
        "http://localhost:05173",
        "http://localhost:0",
        "http://localhost:٥١٧٣",
        "*",
    ],
)
def test_cli_dev_origin_rejected(monkeypatch, tmp_path: Path, origin: str) -> None:
    result, seen = _run_cli(monkeypatch, tmp_path, origin)
    assert result.exit_code == 2
    assert not seen
