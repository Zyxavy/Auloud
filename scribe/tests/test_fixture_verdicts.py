"""Cross-check Player's fixture matrix against Scribe's checked diagnostic snapshots."""

import csv
import json
from pathlib import Path

from dev.export_expected import EXPECTED


def test_player_fixture_matrix_matches_scribe_diagnostics() -> None:
    table = Path(__file__).resolve().parents[2] / "spec" / "fixture-verdicts.tsv"
    with table.open(encoding="utf-8", newline="") as stream:
        rows = list(csv.DictReader(stream, delimiter="\t"))
    assert [row["fixture"] for row in rows] == sorted(path.stem for path in EXPECTED.glob("*.json"))
    for row in rows:
        name = row["fixture"]
        result = json.loads((EXPECTED / f"{name}.json").read_text(encoding="utf-8"))
        assert result["valid"] == (row["player_diagnostic"] == "-"), name
        first = result["errors"][0] if result["errors"] else {}
        assert row["scribe_file"] == first.get("file", "-"), name
        assert row["scribe_rule"] == first.get("rule", "-"), name
