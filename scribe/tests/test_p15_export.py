# SPDX-License-Identifier: AGPL-3.0-or-later

import json
from pathlib import Path

import pytest
from typer.testing import CliRunner

import build
import cli
from build import plan_build, run_build
from bundle.models import ChapterFile
from bundle.validate import probe_audio_ffprobe, validate_bundle
from bundle.writer import BundleWriteError, write_bundle
from draft import book_id_for_file, book_id_for_range
from test_build import FakeEngine, _make_epub, _needs_ffmpeg


def test_switch_codec_and_repackage_without_original(tmp_path: Path) -> None:
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["One"])
    book_id, sha = book_id_for_file(source)
    out = tmp_path / "bundle"
    options = dict(work_root=tmp_path / "work", engine=FakeEngine())

    def export(**flags):
        result = run_build(source, out_dir=out, show_progress=False, **options, **flags)
        assert validate_bundle(out).ok
        manifest = json.loads((out / "manifest.json").read_bytes())
        assert manifest["id"] == book_id
        assert "source_index" not in manifest["chapters"][0]
        return result, manifest, json.loads((out / "text/ch001.json").read_bytes())

    _, original, text = export()
    assert original["spec_version"] == "1.1"
    mp3 = (out / "audio/ch001.mp3").read_bytes()
    result, compact, chapter = export(omit_source=True)
    assert result.skipped == 1
    assert compact["source"] == {"omitted": True, "sha256": sha}
    assert not (out / "source").exists()
    assert compact["audio"] == original["audio"]
    assert compact["spec_version"] == chapter["spec_version"] == "1.3"
    assert (out / "audio/ch001.mp3").read_bytes() == mp3

    assert plan_build(source, codec="opus", **options).to_render_chapters == 1
    result, opus, chapter = export(codec="opus")
    assert result.rendered == 1
    assert opus["spec_version"] == "1.3"
    assert opus["audio"] == dict(
        format="opus", channels=1, sample_rate=48000, bitrate_kbps=32, cbr=True
    )
    assert chapter == {**text, "spec_version": "1.3"}
    assert opus["source"] == original["source"]
    assert not (out / "audio/ch001.mp3").exists()
    probe = probe_audio_ffprobe(out / "audio/ch001.ogg")
    assert (probe.codec, probe.container, probe.cbr_frames) == ("opus", "ogg", True)
    assert abs(probe.duration_ms - chapter["duration_ms"]) <= 50
    copy = out / "source/book.epub"
    assert copy.read_bytes() == source.read_bytes()
    copy.write_bytes(b"changed")
    assert any("sha256 mismatch" in e for e in validate_bundle(out).errors)

    assert plan_build(source, codec="opus", **options).cached_chapters == 1
    result, _, _ = export(codec="opus", omit_source=True)
    assert result.skipped == 1
    assert not (out / "source").exists()
    result, restored, _ = export()
    assert result.skipped == 1
    assert restored["spec_version"] == "1.1"
    assert (out / "audio/ch001.mp3").read_bytes() == mp3
    assert not (out / "audio/ch001.ogg").exists()


@pytest.mark.parametrize("selection, indices", [("1", [1]), ("2-3", [2, 3])])
def test_cli_opus_range(tmp_path, monkeypatch, selection, indices):
    _needs_ffmpeg()
    monkeypatch.setattr(build, "create_engine", lambda *args, **kwargs: FakeEngine())
    source = _make_epub(tmp_path / "book.epub", ["One", "Two", "Three"])
    _, sha = book_id_for_file(source)
    out = tmp_path / "out"
    outcome = CliRunner().invoke(
        cli.app,
        [
            "build",
            str(source),
            "--engine",
            "python",
            "--no-progress",
            "--work-dir",
            str(tmp_path / "work"),
            "--out-dir",
            str(out),
            "--chapters",
            selection,
            "--codec",
            "opus",
            "--omit-source",
        ],
    )
    assert outcome.exit_code == 0, outcome.output
    assert "bundle 1.3" in outcome.output
    assert "source verification" in outcome.output and "Original" in outcome.output
    assert validate_bundle(out).ok
    manifest = json.loads((out / "manifest.json").read_bytes())
    assert manifest["id"] == book_id_for_range(sha, indices)
    assert manifest["source"] == {"omitted": True, "sha256": sha}
    assert not (out / "source").exists()
    assert [c["source_index"] for c in manifest["chapters"]] == indices
    for pos, entry in enumerate(manifest["chapters"], 1):
        chapter = json.loads((out / entry["text"]).read_bytes())
        assert entry["audio"] == f"audio/ch{pos:03d}.ogg"
        assert entry["index"] == chapter["chapter"] == pos
        assert chapter["source_index"] == indices[pos - 1]
        assert chapter["spec_version"] == manifest["spec_version"] == "1.3"


def test_compact_options_reject_device_chapters(tmp_path):
    source = _make_epub(tmp_path / "book.epub", ["One"])
    chapter = ChapterFile(spec_version="2.0", chapter=1, title="One", blocks=[])
    out = tmp_path / "out"
    for options in (dict(codec="opus"), dict(omit_source=True)):
        with pytest.raises(BundleWriteError, match="rendered PC"):
            write_bundle([chapter], [tmp_path / "missing"], source, out, **options)
    assert not out.exists()
