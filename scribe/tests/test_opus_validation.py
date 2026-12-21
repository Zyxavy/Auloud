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

"""PC 1.3 validation against real Ogg Opus chapters."""

import json
import shutil
import subprocess
from pathlib import Path

import pytest

from bundle.inspect import format_inspect, inspect_bundle
from bundle.models import Manifest
from bundle.validate import probe_audio_ffprobe, validate_bundle

FIXTURES = Path(__file__).resolve().parents[2] / "spec" / "fixtures"
GOLDEN = FIXTURES / "rendered-opus-golden"


@pytest.fixture
def book(tmp_path: Path) -> Path:
    return shutil.copytree(GOLDEN, tmp_path / "book")


def test_golden_playable_duration_and_speakers() -> None:
    assert validate_bundle(GOLDEN).errors == []
    assert probe_audio_ffprobe(GOLDEN / "audio/ch001.ogg").duration_ms == 1000
    report = inspect_bundle(GOLDEN)
    assert report.speaker_ms == {"Ana": 500, "Ben": 500}
    assert "Ogg Opus" in format_inspect(report)
    data = json.loads((GOLDEN / "manifest.json").read_text())
    assert Manifest.from_dict(data).to_dict()["source"] == data["source"]


@pytest.mark.parametrize(
    ("fixture", "reason"),
    [
        ("bad-opus-omission", "invalid source omission"),
        ("bad-opus-version", "Opus requires spec 1.3"),
    ],
)
def test_shared_errors(fixture: str, reason: str) -> None:
    assert validate_bundle(FIXTURES / fixture).errors == [f"manifest.json: {reason}"]


@pytest.mark.parametrize(
    "source",
    [
        None,
        {},
        {"file": None},
        {"omitted": True, "file": None},
        {"omitted": True, "file": "source/book.epub"},
        {"omitted": None},
        {"omitted": 1},
        {"omitted": "true"},
        {"omitted": True, "sha256": "z" * 64},
        {"omitted": True, "sha256": None},
    ],
)
def test_source_requires_one_form_and_hex_digest(book: Path, source: dict | None) -> None:
    path = book / "manifest.json"
    data = json.loads(path.read_text())
    if source is None:
        del data["source"]
    else:
        data["source"] = {"sha256": "0" * 64, **source}
    path.write_text(json.dumps(data))
    assert any("source" in error for error in validate_bundle(book).errors)


def test_included_source_must_match_hash(book: Path) -> None:
    path = book / "manifest.json"
    data = json.loads(path.read_text())
    original = book / "source/book.epub"
    original.parent.mkdir()
    original.write_bytes(b"auloud-opus-golden-source-v1")
    assert not validate_bundle(book).ok
    del data["source"]["omitted"]
    data["source"]["file"] = "source/book.epub"
    path.write_text(json.dumps(data))
    assert validate_bundle(book).ok
    original.write_bytes(b"changed")
    assert any("sha256 mismatch" in error for error in validate_bundle(book).errors)


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("channels", 2),
        ("sample_rate", 24000),
        ("bitrate_kbps", 24),
        ("cbr", False),
        ("format", "mp3"),
        ("format", "m4a"),
    ],
)
def test_opus_requires_matching_declaration(book: Path, key: str, value: object) -> None:
    path = book / "manifest.json"
    data = json.loads(path.read_text())
    data["audio"][key] = value
    path.write_text(json.dumps(data))
    assert not validate_bundle(book).ok


def test_chapter_version_must_match(book: Path) -> None:
    path = book / "text/ch001.json"
    data = json.loads(path.read_text())
    data["spec_version"] = "1.2"
    path.write_text(json.dumps(data))
    assert any("spec_version" in error for error in validate_bundle(book).errors)


@pytest.mark.parametrize(
    ("channels", "rate", "frame", "vbr"),
    [
        (2, "32k", 20, "off"),
        (1, "24k", 20, "off"),
        (1, "64k", 10, "off"),
        (1, "32k", 20, "on"),
    ],
)
def test_reject_nonconforming_opus(
    book: Path, channels: int, rate: str, frame: int, vbr: str
) -> None:
    subprocess.run(
        [
            "ffmpeg",
            "-v",
            "error",
            "-y",
            "-f",
            "lavfi",
            "-i",
            "sine=duration=1",
            "-c:a",
            "libopus",
            "-ac",
            str(channels),
            "-b:a",
            rate,
            "-vbr",
            vbr,
            "-frame_duration",
            str(frame),
            str(book / "audio/ch001.ogg"),
        ],
        check=True,
    )
    assert any("audio/ch001.ogg" in error for error in validate_bundle(book).errors)


@pytest.mark.parametrize("damage", ["truncate", "chain", "crc", "wrong_container"])
def test_reject_damaged_audio(book: Path, damage: str) -> None:
    path = book / "audio/ch001.ogg"
    audio = path.read_bytes()
    path.write_bytes(
        {
            "truncate": audio[:-1],
            "chain": audio + audio,
            "crc": audio[:-1] + bytes([audio[-1] ^ 1]),
            "wrong_container": b"RIFF" + audio[4:],
        }[damage]
    )
    assert any("audio/ch001.ogg" in error for error in validate_bundle(book).errors)


@pytest.mark.parametrize(("duration", "valid"), [(1050, True), (1051, False)])
def test_playable_duration_tolerance(book: Path, duration: int, valid: bool) -> None:
    path = book / "manifest.json"
    data = json.loads(path.read_text())
    data["chapters"][0]["duration_ms"] = duration
    path.write_text(json.dumps(data))
    chapter = book / "text/ch001.json"
    text = json.loads(chapter.read_text())
    text["duration_ms"] = duration
    chapter.write_text(json.dumps(text))
    result = validate_bundle(book)
    assert result.ok is valid
    if not valid:
        assert any("Opus duration" in error for error in result.errors)


def test_legacy_omission_rejected(tmp_path: Path) -> None:
    book = shutil.copytree(FIXTURES / "bad-opus-version", tmp_path / "book")
    path = book / "manifest.json"
    data = json.loads(path.read_text())
    data["source"] = {"sha256": "a" * 64, "omitted": True}
    path.write_text(json.dumps(data))
    assert "manifest.json: invalid source omission" in validate_bundle(book).errors
