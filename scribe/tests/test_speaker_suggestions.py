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

import json
from pathlib import Path

import pytest
import yaml
from typer.testing import CliRunner

from cli import app
from text import speaker_suggestions as suggestions
from cast_edit import read_cast_state, validate_ops_atomic, mutate_cast


@pytest.fixture
def draft(tmp_path: Path) -> Path:
    lines = [
        ("First quote", "high"),
        ("Keep this key", "low"),
        ("Keep this regex", "low"),
        ("Who said this?", "low"),
    ]
    blocks = []
    for number, (text, confidence) in enumerate(lines, 1):
        blocks.append(
            {
                "id": number,
                "type": "para",
                "sentences": [
                    {
                        "sid": number,
                        "speaker": "unknown",
                        "text": text,
                        "kind": "dialogue",
                        "confidence": confidence,
                        "quote": {"chapter": 1, "block": number, "quote": 1},
                    }
                ],
            }
        )
    blocks[-1]["sentences"].append(
        {
            "sid": 5,
            "speaker": "narrator",
            "text": " Alice looked up.",
            "kind": "narration",
        }
    )
    (tmp_path / "script.json").write_text(
        json.dumps(
            {
                "chapters": [
                    {"spec_version": "1.0", "chapter": 1, "title": "One", "blocks": blocks}
                ],
            }
        ),
        encoding="utf-8",
    )
    (tmp_path / "cast.yaml").write_text(
        yaml.safe_dump(
            {
                "narrator": {"engine": "kokoro", "voice": "am_onyx", "speed": 1.0},
                "characters": {"Alice": {"voice": "af_bella", "speed": 1.0}},
                "default_female": {"voice": "af_bella", "speed": 1.0},
                "default_male": {"voice": "am_adam", "speed": 1.0},
                "overrides": [
                    {"chapter": 1, "block": 2, "quote": 1, "speaker": "Alice"},
                    {"match": "^Keep this regex$", "speaker": "Alice"},
                ],
            }
        ),
        encoding="utf-8",
    )
    return tmp_path


@pytest.fixture
def ollama(monkeypatch):
    responses = {
        "/api/status": {"cloud": {"disabled": True}},
        "/api/tags": {"models": [{"name": "test:latest"}]},
        "/api/show": {"model_info": {"general.architecture": "test"}},
        "/api/generate": {"done": True, "response": '{"speaker":"Alice"}'},
    }
    calls = []

    def request(path, payload=None):
        calls.append((path, payload))
        return responses[path]

    monkeypatch.setattr(suggestions, "_request", request)
    return responses, calls


def test_opt_in_skips_high_confidence_and_manual_overrides(draft, ollama):
    _, calls = ollama
    cast_before = (draft / "cast.yaml").read_bytes()
    script_before = (draft / "script.json").read_bytes()
    result = CliRunner().invoke(app, ["suggest-speakers", str(draft), "--model", "test:latest"])
    assert result.exit_code == 0, result.output
    [proposal] = json.loads(result.stdout)
    assert proposal["block"] == 4
    assert proposal["suggested_speaker"] == "Alice"
    assert proposal["evidence"] == "Alice"
    assert [call[0] for call in calls] == ["/api/status", "/api/tags", "/api/show", "/api/generate"]
    prompt = json.loads(calls[-1][1]["prompt"])
    assert prompt["target_quote"] == "Who said this?"
    assert prompt["cast_ids"] == ["Alice"]
    assert (draft / "cast.yaml").read_bytes() == cast_before
    assert (draft / "script.json").read_bytes() == script_before

    current, mtime, _ = read_cast_state(draft)
    accepted, errors = validate_ops_atomic(current, [proposal["override"]])
    assert errors == []
    mutate_cast(
        draft.parent, draft.name, work_dir=draft, replacement=accepted, expected_mtime=mtime
    )
    cast, _, _ = read_cast_state(draft)
    assert cast["overrides"][:2] == current["overrides"]
    assert cast["overrides"][2] == {"chapter": 1, "block": 4, "quote": 1, "speaker": "Alice"}


@pytest.mark.parametrize(
    ("endpoint", "value"),
    [
        ("/api/status", {"cloud": {"disabled": False}}),
        ("/api/tags", {"models": []}),
        ("/api/show", {"model_info": {"general.architecture": "test"}, "remote_host": "remote"}),
    ],
)
def test_model_preflight_keeps_quote_local(draft, ollama, endpoint, value):
    responses, calls = ollama
    responses[endpoint] = value
    with pytest.raises(ValueError, match="cloud|installed model|installed weights"):
        suggestions.suggest_speakers(draft, model="test:latest")
    assert all(path != "/api/generate" for path, _ in calls)


@pytest.mark.parametrize(
    "response",
    [
        "not json",
        '{"speaker":"Made up"}',
        '{"speaker":"Alice","extra":1}',
    ],
)
def test_malformed_response_cannot_supply_an_override(draft, ollama, response):
    responses, _ = ollama
    responses["/api/generate"]["response"] = response
    with pytest.raises(ValueError, match="allowed cast ID"):
        suggestions.suggest_speakers(draft, model="test:latest")


def test_abstention_has_no_override(draft, ollama):
    responses, _ = ollama
    responses["/api/generate"]["response"] = '{"speaker":null}'
    [proposal] = suggestions.suggest_speakers(draft, model="test:latest")
    assert proposal["suggested_speaker"] is None
    assert proposal["override"] is None


def test_model_name_in_dialogue_or_part_of_a_word_is_not_evidence(draft, ollama):
    script = json.loads((draft / "script.json").read_text(encoding="utf-8"))
    sentences = script["chapters"][0]["blocks"][-1]["sentences"]
    sentences[0]["text"] = "Alice, where are you?"
    sentences[1]["text"] = " Aliceville was silent."
    (draft / "script.json").write_text(json.dumps(script), encoding="utf-8")
    [proposal] = suggestions.suggest_speakers(draft, model="test:latest")
    assert proposal["model_speaker"] == "Alice"
    assert proposal["suggested_speaker"] is None
    assert proposal["override"] is None


def test_suggest_one_quote_rejects_stale_text_before_model_request(draft, ollama):
    _, calls = ollama
    script = json.loads((draft / "script.json").read_text(encoding="utf-8"))
    cast, _, _ = read_cast_state(draft)
    with pytest.raises(ValueError, match="quote changed"):
        suggestions.review_quotes(
            script, cast, model="test:latest", limit=1, target=(1, 4, 1), expected_text="Old quote"
        )
    assert not calls


def test_cancelled_review_leaves_cast_untouched(draft, monkeypatch):
    def cancelled(*args, **kwargs):
        raise KeyboardInterrupt

    monkeypatch.setattr(suggestions, "_request", cancelled)
    before = (draft / "cast.yaml").read_bytes()
    result = CliRunner().invoke(app, ["suggest-speakers", str(draft), "--model", "test:latest"])
    assert result.exit_code == 130
    assert "cancelled" in result.output
    assert (draft / "cast.yaml").read_bytes() == before


def test_offline_cast_workflow(draft, monkeypatch):
    from cli_cast import patch, quotes, show
    from cli_contract import Failure

    monkeypatch.setattr(suggestions, "_request", lambda *_: pytest.fail("network"))
    book = draft / ".scribe" / "demo"
    book.mkdir(parents=True)
    for name in ("script.json", "cast.yaml"):
        (draft / name).rename(book / name)
    path = book / "cast.yaml"
    saved = b"# hand notes\n" + path.read_bytes()
    path.write_bytes(saved)
    initial = show("demo", draft)
    assert initial.warnings and initial.data["low_confidence_total"] == 3
    rev = initial.data["cast_revision"]

    def listing(eligible=False, speaker=""):
        return quotes("demo", draft, "low", eligible, speaker, "", True, 1, 10)

    assert listing()["total"] == 3
    page = listing(True)
    assert page["candidate_speaker_ids"] == ["Alice"]
    (item,) = page["quotes"]
    assert item["context"]["target_quote"] == "Who said this?"
    add = dict(op="add_character", character="Mira", aliases=["Miranda"], voice="af_bella")
    override = dict(op="add_override", chapter=1, block=4, quote=1, speaker="Mira")
    ops = draft / "ops.json"

    def apply(batch, dry=False):
        ops.write_text(json.dumps(batch))
        return patch("demo", draft, ops, rev, dry, True).data

    for bad in (
        dict(character="ALICE"),
        dict(character="Narrator"),
        dict(aliases=["Alice"]),
        dict(voice="bad-voice"),
        dict(aliases=["Mira"]),
        dict(engine="unknown"),
    ):
        with pytest.raises(Failure):
            apply([add | bad, override])
        assert path.read_bytes() == saved
    preview = apply([add, override], True)
    assert path.read_bytes() == saved
    assert preview["impact"]["chapters"] == [1]
    result = apply([add, override])
    assert result["cast"]["characters"]["Mira"]["speed"] == 1.0
    assert result["impact"] == preview["impact"]
    assert listing(speaker="Mira")["quotes"][0]["resolved"] == "Mira"
    assert listing(True)["total"] == 0
    committed = path.read_bytes()
    with pytest.raises(Failure, match="conflict"):
        apply([add, override])
    assert path.read_bytes() == committed


def test_context_bounds_and_eligibility(draft):
    from cast_review import quote_page

    script = json.loads((draft / "script.json").read_bytes())
    blocks = script["chapters"][0]["blocks"]
    blocks[2]["sentences"][0]["text"] = "Keep this regex" + "x" * 2000
    blocks[3]["sentences"][1]["text"] = "n" * 2000
    cast, _, _ = read_cast_state(draft)
    page = quote_page(script, cast, "demo", "low", 1, 10, "", "", with_context=True)
    long_quote, target = page["quotes"][-2:]
    assert len(long_quote["context"]["target_quote"]) == 1200
    assert len(long_quote["context"]["next_paragraph"]) == 650
    assert len(target["context"]["previous_paragraph"]) == 650
    assert len(target["context"]["target_paragraph"]) == 1200
    eligible = quote_page(script, cast, "demo", "low", 1, 10, "", "", eligible=True)
    assert [item["block"] for item in eligible["quotes"]] == [4]
