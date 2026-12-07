# SPDX-License-Identifier: AGPL-3.0-or-later
from __future__ import annotations

import threading
import time
from pathlib import Path

import pytest

from test_gpu_overlay import write_requirements, write_wheels


class FakePip:
    pid = None

    def __init__(self, code: int = 0) -> None:
        self.code = code
        self.release = threading.Event()

    def wait(self, timeout: float = 5) -> int:
        assert self.release.wait(timeout)
        return self.code

    def terminate(self) -> None:
        self.code = 1
        self.release.set()


@pytest.fixture
def gpu_client(tmp_path: Path, monkeypatch):
    from fastapi.testclient import TestClient
    import gpu_overlay
    from ui.app import create_app

    path = tmp_path / "overlay"
    requirements = write_requirements(tmp_path / "gpu-requirements.txt")
    process = FakePip()
    monkeypatch.setattr(gpu_overlay, "detect_gpu", lambda: (True, "NVIDIA Test"))

    def spawn(job, _folder):
        assert job["kind"] == "gpu-setup"
        write_wheels(path.with_name("overlay.partial"))
        return process

    app = create_app(
        tmp_path / "books",
        token="test-token",
        gpu_overlay_dir=path,
        gpu_requirements_path=requirements,
        spawn_fn=spawn,
    )
    with TestClient(app, headers={"host": "localhost", "X-Auloud-Token": "test-token"}) as client:
        yield client, path, process
    process.release.set()


def wait_job(client, job_id, expected):
    deadline = time.monotonic() + 5
    while time.monotonic() < deadline:
        result = client.get(f"/api/jobs/{job_id}").json()
        if result["state"] in ("done", "failed", "cancelled"):
            assert result["state"] == expected, result
            return
        time.sleep(0.02)
    pytest.fail(f"job did not reach {expected}")


def test_setup_requires_license_and_detected_gpu(gpu_client, monkeypatch) -> None:
    import gpu_overlay

    client, _, _ = gpu_client
    rejected = client.post("/api/gpu/setup", json={})
    assert rejected.status_code == 400
    assert rejected.json()["rule"] == "license-not-accepted"
    monkeypatch.setattr(gpu_overlay, "detect_gpu", lambda: (False, None))
    response = client.post("/api/gpu/setup", json={"accept_license": True})
    assert response.status_code == 409
    assert response.json()["rule"] == "gpu-not-detected"


def test_setup_waits_behind_another_job(gpu_client) -> None:
    client, path, process = gpu_client
    manager = client.app.state.jobs
    manager._save({"id": "other", "kind": "draft", "state": "running"})
    response = client.post("/api/gpu/setup", json={"accept_license": True})
    assert response.json()["state"] == "queued"
    assert not path.with_name("overlay.partial").exists()
    assert client.delete("/api/gpu").status_code == 409
    manager._save({"id": "other", "kind": "draft", "state": "done"})
    manager._pump_queue()
    process.release.set()
    wait_job(client, response.json()["id"], "done")


@pytest.mark.parametrize("outcome", ["done", "failed", "cancelled"])
def test_gpu_job_uses_fifo_and_cleans_staging(gpu_client, outcome) -> None:
    client, path, process = gpu_client
    response = client.post("/api/gpu/setup", json={"accept_license": True})
    assert response.status_code == 202, response.text
    job = response.json()
    assert job["kind"] == "gpu-setup"
    assert job["book_id"] is None
    assert (
        client.post("/api/gpu/setup", json={"accept_license": True}).json()["rule"]
        == "gpu-setup-running"
    )
    assert client.post(f"/api/jobs/{job['id']}/pause").status_code == 409
    assert client.delete("/api/gpu").status_code == 409
    if outcome == "cancelled":
        assert client.post(f"/api/jobs/{job['id']}/cancel").status_code == 200
    else:
        process.code = 0 if outcome == "done" else 1
        process.release.set()
    wait_job(client, job["id"], outcome)
    assert not path.with_name("overlay.partial").exists()
    assert path.exists() == (outcome == "done")
    if outcome == "done":
        assert (path / "overlay-manifest.json").is_file()
        assert client.get("/api/gpu").json()["overlay"] == "installed"
        events = client.get(f"/api/jobs/{job['id']}/events").text
        assert all(
            event in events
            for event in ("gpu_download", "gpu_install", "gpu_done", "restart_required")
        )
        assert client.delete("/api/gpu").json() == {"overlay": "none"}
        assert not path.exists()
