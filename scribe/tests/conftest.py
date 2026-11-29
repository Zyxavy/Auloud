"""Keep the suite off the real Rust orchestrator and the GPU (DE3).

``--engine auto`` would find the built binary and query nvidia-smi on a dev box, so every
test stubs both unless it is marked ``real_orchestrator`` and calls them for real.
"""

import pytest

import rust_engine


@pytest.fixture(autouse=True)
def _no_real_orchestrator_or_gpu(
    request: pytest.FixtureRequest, monkeypatch: pytest.MonkeyPatch
) -> None:
    if request.node.get_closest_marker("real_orchestrator"):
        return
    monkeypatch.setattr(rust_engine, "find_orchestrator_binary", lambda: None)
    monkeypatch.setattr(rust_engine, "free_vram_mb", lambda: None)
