import json
import sys
import wave

import pytest

import cli
from test_build import FAIL_MARKER, _make_epub, _needs_ffmpeg
from test_speech_review import ReviewEngine


def test_headless_speech_review(tmp_path, monkeypatch, capsysbinary):
    _needs_ffmpeg()
    workspace = tmp_path / "workspace"
    workspace.mkdir()
    monkeypatch.chdir(workspace)

    class SilentRetryEngine(ReviewEngine):
        def synth(self, text, voice, speed):
            # Keep both halves of the replacement take silent for manual acceptance.
            return super().synth(FAIL_MARKER if text in FAIL_MARKER else text, voice, speed)

    monkeypatch.setattr("build.create_engine", lambda *a, **kw: SilentRetryEngine())
    _make_epub(workspace / "book.epub", ["First", "Second"], marker_chapter=2)

    def run(*args, code=0):
        monkeypatch.setattr(sys, "argv", ["scribe", *args, "--json"])
        with pytest.raises(SystemExit) as exit:
            cli.main()
        captured = capsysbinary.readouterr()
        assert exit.value.code == code, captured
        doc = json.loads(captured.out)
        assert doc["ok"] == (code == 0)
        return doc

    book = run("draft", "book.epub")["data"]["source_book_id"]
    build = ["build", "book.epub", "--chapters", "2", "--review-speech", "--engine", "python"]
    plan = run(*build, "--plan")["data"]
    assert plan["selected_chapters"] == [2]
    assert plan["source_book_id"] == book != plan["bundle_id"]
    assert run(*build, "--codec", "bad", code=1)["error"]["rule"] == "operational"
    paused = run(*build, "--events-jsonl", "events.jsonl", "--backend-json", "backend.json", code=3)
    assert json.loads((workspace / "backend.json").read_bytes())["engine"] == "python"
    assert (workspace / "events.jsonl").stat().st_size > 0
    assert paused["error"]["rule"] == "speech-review-required"
    assert paused["data"]["source_book_id"] == book
    assert paused["data"]["bundle_id"] == plan["bundle_id"]

    def review(action, *args, code=0):
        return run("review", action, book, *args, "--workspace", ".", code=code)["data"]

    row, = review("list")["findings"]
    assert row["reasons"] and not row["failure"] and not row["retried"]
    assert "retry" in row["actions"]
    review("clip", row["id"], "--out", "preview.wav")
    with wave.open("preview.wav") as clip:
        assert clip.getnframes() > 0
    review("retry", row["id"])
    review("clip", row["id"], "--out", "stale.wav", code=1)
    assert not (workspace / "stale.wav").exists()
    run(*build, code=3)
    retried, = review("list")["findings"]
    assert retried["retried"] and "retry" not in retried["actions"]
    review("retry", retried["id"], code=1)
    review("accept", retried["id"])
    assert review("list")["findings"] == []
    result = run(*build, "--events-jsonl", "events.jsonl")["data"]
    published = json.loads((workspace / "events.jsonl").read_bytes().splitlines()[-1])
    from folder_transfer import export_metadata
    assert published["bundle_id"] == plan["bundle_id"]
    assert published["bundle_revision"]
    assert published["bundle_revision"] == export_metadata(workspace / result["bundle"])["revision"]
    assert result["source_book_id"] == book
    assert result["bundle_id"] == plan["bundle_id"]
    assert run("inspect", result["bundle"], "--speakers")["data"]["bundle_id"] == plan["bundle_id"]
    run("validate", result["bundle"])
    receipt = run("transfer", book, "--workspace", ".", "--bundle", result["bundle"],
                  "--destination", str(tmp_path / "usb"))["data"]
    assert receipt["verified"]
    run("validate", receipt["destination"])
