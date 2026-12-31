import json
import sys
from pathlib import Path

import pytest

import cli
import test_build
from test_speech_review import ReviewEngine


def test_headless_agent_workflow(tmp_path, monkeypatch, capsysbinary):
    test_build._needs_ffmpeg()
    monkeypatch.chdir(tmp_path)
    monkeypatch.setattr(test_build, "SENTENCE", f"“{test_build.SENTENCE}” she said.")
    test_build._make_epub(tmp_path / "book.epub", ["First", "Second"], marker_chapter=2)

    def run(command, *args, code=0, rule=None):
        monkeypatch.setattr(sys, "argv", ["scribe", "--json", command, *args])
        with pytest.raises(SystemExit) as exit:
            cli.main()
        captured = capsysbinary.readouterr()
        assert exit.value.code == code, captured
        doc = json.loads(captured.out)
        assert doc["schema_version"] == 1
        assert doc["command"] == command
        assert doc["ok"] is (code == 0)
        assert (doc["error"]["rule"] if code else doc["error"]) == rule
        return doc["data"]

    commands = run("capabilities")["commands"]
    assert {
        "doctor",
        "draft",
        "cast show",
        "cast quotes",
        "cast patch",
        "narration show",
        "narration matches",
        "narration set",
        "build",
        "review",
        "validate",
        "inspect",
    } <= commands.keys()
    doctor = run(
        "doctor", "--for", "build", "--models-dir", "missing", code=1, rule="model-missing"
    )
    assert doctor["profile"] == "build"
    assert any(c["name"] == "models" and c["status"] == "FAIL" for c in doctor["checks"])

    book = run("draft", "book.epub")["source_book_id"]
    workspace = (book, "--workspace", ".")
    cast = run("cast", "show", *workspace)
    page = run("cast", "quotes", *workspace, "--search", "alder")
    assert page["draft_revision"] == cast["draft_revision"]
    quote = next(q for q in page["quotes"] if q["chapter"] == 2)
    ops = [
        {"op": "add_character", "character": "Mira", "voice": "af_heart"},
        {
            "op": "add_override",
            "speaker": "Mira",
            **{key: quote[key] for key in ("chapter", "block", "quote")},
        },
    ]
    Path("ops.json").write_text(json.dumps(ops), encoding="utf-8")
    patch = (
        "cast",
        "patch",
        *workspace,
        "--ops-file",
        "ops.json",
        "--expected-revision",
        cast["cast_revision"],
    )
    saved = run(*patch)
    assert saved["cast_revision"] != cast["cast_revision"]
    run(*patch, code=1, rule="conflict")
    assert (
        run("cast", "quotes", *workspace, "--speaker", "Mira")["quotes"][0]["text"] == quote["text"]
    )

    settings = run("narration", "show", *workspace)
    rules = [{"match": "alder", "say": "awl der"}]
    Path("speech.json").write_text(json.dumps({"rules": rules}), encoding="utf-8")
    matches = run(
        "narration", "matches", *workspace, "--rules-file", "speech.json", "--chapters", "2"
    )
    assert matches["counts"][0]["inside"] > 0
    assert matches["counts"][0]["other_chapters"] == [1]
    run(
        "narration",
        "set",
        *workspace,
        "--input",
        "speech.json",
        "--expected-revision",
        settings["revision"],
    )
    assert run("narration", "show", *workspace)["rules"] == rules

    build = ("build", "book.epub", "--chapters", "2", "--review-speech", "--engine", "python")
    plan = run(*build, "--plan")
    assert plan["selected_chapters"] == [2]
    assert plan["source_book_id"] == book != plan["bundle_id"]

    def interrupt(*args, **kwargs):
        raise KeyboardInterrupt

    monkeypatch.setattr("build.create_engine", interrupt)
    run(*build, code=130, rule="interrupted")
    engine = ReviewEngine()
    monkeypatch.setattr("build.create_engine", lambda *args, **kwargs: engine)
    paused = run(*build, code=3, rule="speech-review-required")
    assert paused["bundle_id"] == plan["bundle_id"]
    assert any("awl der" in text for text in engine.calls)
    (finding,) = run("review", "list", *workspace)["findings"]
    assert finding["chapter"] == 2 and "retry" in finding["actions"]
    clip = run("review", "clip", *workspace, finding["id"], "--out", "review.wav")
    assert Path(clip["clip"]).read_bytes().startswith(b"RIFF")
    run("review", "retry", *workspace, finding["id"])
    result = run(*build)
    assert run("review", "list", *workspace)["findings"] == []
    bundle = result["bundle"]
    assert Path(run("validate", bundle)["bundle"]).resolve() == Path(bundle).resolve()
    inspected = run("inspect", bundle)
    assert inspected["bundle_id"] == result["bundle_id"] == plan["bundle_id"]
    assert inspected["total_duration_ms"] > 0
