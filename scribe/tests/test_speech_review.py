"""Integration coverage for private speech review and one-shot retries."""

from __future__ import annotations

import hashlib
import json
from pathlib import Path

import numpy as np
import pytest

from audio import review
from build import BuildError, run_build
from draft import book_id_for_file
from test_build import FAIL_MARKER, _make_epub, _needs_ffmpeg
from tts.base import TTSEngine


class ReviewEngine(TTSEngine):
    """Plausible-duration sine speech, with one deliberately silent line."""

    @property
    def sample_rate(self) -> int:
        return 24_000

    @property
    def engine_version(self) -> str:
        return "speech-review-test"

    def __init__(self, *, silence: bool = True, fail: bool = False) -> None:
        self.silence = silence
        self.fail = fail
        self.calls: list[str] = []

    def synth(self, text: str, voice: str, speed: float) -> np.ndarray:
        self.calls.append(text)
        if FAIL_MARKER in text and self.fail:
            raise RuntimeError("speech review test synthesis failure")
        if FAIL_MARKER in text and self.silence:
            return np.zeros(24_000, dtype=np.float32)
        count = max(6_000, int(len(text) / 15 * self.sample_rate))
        t = np.arange(count, dtype=np.float32) / self.sample_rate
        return (0.35 * np.sin(2 * np.pi * 220 * t)).astype(np.float32)


def _build(tmp_path: Path, *, engine=None, review_speech: bool = False, strict=False, force=None):
    return run_build(
        tmp_path / "book.epub",
        work_root=tmp_path / "work",
        out_dir=tmp_path / "out",
        engine=engine or ReviewEngine(),
        review_speech=review_speech,
        strict=strict,
        force_chapters=force,
        show_progress=False,
    )


def _work(root: Path) -> Path:
    return root / "work" / book_id_for_file(root / "book.epub")[0]


def _fixture(tmp_path: Path) -> None:
    _needs_ffmpeg()
    _make_epub(tmp_path / "book.epub", ["Chapter One"], marker_chapter=1)


def _sha(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def test_findings_gate_export_and_default_build_still_reports(tmp_path: Path) -> None:
    _fixture(tmp_path)
    _build(tmp_path)
    manifest = tmp_path / "out" / "manifest.json"
    prior = _sha(manifest)
    rows = review.findings(_work(tmp_path))
    assert len(rows) == 1
    row = rows[0]
    assert {"id", "chapter", "sid", "reasons", "failure", "retried", "text"} <= row.keys()
    assert row["chapter"] == 1 and row["text"] == FAIL_MARKER
    assert row["reasons"] and all(isinstance(code, str) for code in row["reasons"])
    assert row["failure"] is False and row["retried"] is False

    preview = review.preview_path(_work(tmp_path), row["id"])
    preview.unlink()
    with pytest.raises(BuildError, match="speech review"):
        _build(tmp_path, review_speech=True)
    assert preview.is_file()
    assert _sha(manifest) == prior


def test_retry_replaces_only_flagged_line_and_reuse_is_stable(tmp_path: Path) -> None:
    _fixture(tmp_path)
    initial = ReviewEngine()
    first = _build(tmp_path, engine=initial)
    (row,) = review.findings(_work(tmp_path))
    review.decide(_work(tmp_path), row["id"], "retry")

    before = json.loads((first.bundle_dir / "text/ch001.json").read_bytes())
    original = next(
        s for b in before["blocks"] for s in b.get("sentences", []) if s["text"] == FAIL_MARKER
    )
    retry_engine = ReviewEngine(silence=False)
    retried = _build(tmp_path, engine=retry_engine, review_speech=True)
    assert review.findings(first.work_dir) == []
    assert " ".join(retry_engine.calls) == FAIL_MARKER
    assert len(retry_engine.calls) == 2
    exported = json.loads((retried.bundle_dir / "text" / "ch001.json").read_text(encoding="utf-8"))
    sentences = [s for block in exported["blocks"] for s in block.get("sentences", [])]
    target = next(s for s in sentences if s["text"] == FAIL_MARKER)
    assert target["sid"] == row["sid"]
    assert target["end_ms"] > original["end_ms"]

    cached_engine = ReviewEngine(silence=False)
    _build(tmp_path, engine=cached_engine)
    assert cached_engine.calls == []


def test_accept_survives_forced_rebuild_and_strict_gate_reports_failure(tmp_path: Path) -> None:
    _fixture(tmp_path)
    _build(tmp_path)
    (row,) = review.findings(_work(tmp_path))
    review.decide(_work(tmp_path), row["id"], "accept")
    assert review.findings(_work(tmp_path)) == []
    _build(tmp_path, force="1")
    assert review.findings(_work(tmp_path)) == []

    failed_root = tmp_path / "strict-case"
    failed_root.mkdir()
    _make_epub(failed_root / "book.epub", ["Chapter One"], marker_chapter=1)
    with pytest.raises(BuildError, match="chapter 1 failed"):
        run_build(
            failed_root / "book.epub",
            work_root=failed_root / "work",
            out_dir=failed_root / "out",
            engine=ReviewEngine(silence=False, fail=True),
            strict=True,
            show_progress=False,
        )
    findings = review.findings(_work(failed_root))
    assert any(item["failure"] and item["text"] == FAIL_MARKER for item in findings)
    assert not (failed_root / "out" / "manifest.json").exists()


def test_unresolved_retry_cannot_be_requested_again(tmp_path: Path) -> None:
    _fixture(tmp_path)
    _build(tmp_path)
    (row,) = review.findings(_work(tmp_path))
    review.decide(_work(tmp_path), row["id"], "retry")

    class StillSilent(ReviewEngine):
        def synth(self, text, voice, speed):
            return np.zeros(24_000, dtype=np.float32)

    _build(tmp_path, engine=StillSilent())
    (retried,) = review.findings(_work(tmp_path))
    assert retried["retried"] is True
    with pytest.raises(ValueError):
        review.decide(_work(tmp_path), retried["id"], "retry")


def test_cli_review_and_authenticated_desktop_actions(tmp_path, monkeypatch):
    import io
    import wave

    import cli
    from test_ui_jobs import LOCAL, _api_client, _auth
    from typer.testing import CliRunner

    _fixture(tmp_path)
    monkeypatch.setattr("build.create_engine", lambda *a, **kw: ReviewEngine())
    args = [
        "build",
        str(tmp_path / "book.epub"),
        "--work-dir",
        str(tmp_path / ".scribe"),
        "--models-dir",
        str(tmp_path / "models"),
        "--engine",
        "python",
        "--review-speech",
        "--no-progress",
        "--out-dir",
        str(tmp_path / "out"),
    ]
    result = CliRunner().invoke(cli.app, args)
    assert result.exit_code == 3, result.output
    assert not (tmp_path / "out").exists()
    client, token, _ = _api_client(tmp_path)
    book_id, _ = book_id_for_file(tmp_path / "book.epub")
    base = f"/api/books/{book_id}"
    detail = client.get(base, headers=LOCAL)
    assert detail.status_code == 200, detail.text
    (row,) = detail.json()["speech_review"]
    path = f"{base}/speech/{row['id']}"
    assert client.post(path + "/accept", headers=LOCAL).status_code == 403
    preview = client.post(path + "/listen", headers=_auth(token))
    assert preview.status_code == 200, preview.text
    with wave.open(io.BytesIO(preview.content)) as clip:
        assert clip.getframerate() == 24000 and clip.getnframes() == 24000
    assert client.post(path + "/accept", headers=_auth(token)).json() == []
    assert client.post(path + "/retry", headers=_auth(token)).status_code == 409
    saved = CliRunner().invoke(cli.app, args)
    assert saved.exit_code == 0, saved.output
    assert (tmp_path / "out/manifest.json").exists()
