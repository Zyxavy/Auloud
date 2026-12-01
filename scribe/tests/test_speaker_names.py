# Auloud Scribe turns ebooks into multi-voice audiobooks (PC tool).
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

"""CA7: the dev names map loader and canonicalize (synthetic maps, plus the real P&P file).

Checks: variants and canonical spellings resolve to one name (strip and casefold), an
unknown spelling comes back stripped, a file for another book is refused, a spelling
claimed by two names is refused, malformed files are refused, and the committed
Pride and Prejudice map loads.
"""

from __future__ import annotations

from pathlib import Path

import pytest
import yaml

from dev.speaker_names import NamesError, canonicalize, display_name, load_names

REAL_NAMES = (
    Path(__file__).resolve().parents[2]
    / "spec"
    / "fixtures"
    / "speakers-gold"
    / "names"
    / "pride-and-prejudice.yaml"
)


def _write(tmp_path: Path, body: object) -> Path:
    path = tmp_path / "names.yaml"
    path.write_text(yaml.safe_dump(body, sort_keys=False), encoding="utf-8")
    return path


def test_variants_and_canonical_spelling_resolve_to_the_canonical_name(tmp_path: Path) -> None:
    path = _write(
        tmp_path,
        {
            "book": "b",
            "names": {"Elizabeth Bennet": ["Lizzy", "Miss Eliza Bennet"], "Mary Bennet": []},
        },
    )
    lookup = load_names(path, book="b")
    assert canonicalize("Elizabeth Bennet", lookup) == "Elizabeth Bennet"
    assert canonicalize("  lizzy ", lookup) == "Elizabeth Bennet"
    assert canonicalize("MISS ELIZA BENNET", lookup) == "Elizabeth Bennet"
    assert canonicalize("mary bennet", lookup) == "Mary Bennet"


def test_unknown_spelling_comes_back_stripped(tmp_path: Path) -> None:
    lookup = load_names(_write(tmp_path, {"book": "b", "names": {"A": ["x"]}}))
    assert canonicalize("  a servant ", lookup) == "a servant"


def test_null_variant_list_is_allowed(tmp_path: Path) -> None:
    lookup = load_names(_write(tmp_path, {"book": "b", "names": {"Mr. Bennet": None}}))
    assert canonicalize("mr. bennet", lookup) == "Mr. Bennet"


def test_book_mismatch_is_refused(tmp_path: Path) -> None:
    path = _write(tmp_path, {"book": "b", "names": {"A": []}})
    with pytest.raises(NamesError, match="not 'c'"):
        load_names(path, book="c")


def test_spelling_claimed_by_two_names_is_refused(tmp_path: Path) -> None:
    path = _write(
        tmp_path, {"book": "b", "names": {"Mr. Bingley": ["Bingley"], "Miss Bingley": ["Bingley"]}}
    )
    with pytest.raises(NamesError, match="claimed by both"):
        load_names(path)


def test_canonical_name_that_is_another_names_variant_is_refused(tmp_path: Path) -> None:
    path = _write(tmp_path, {"book": "b", "names": {"Darcy": [], "Fitzwilliam Darcy": ["Darcy"]}})
    with pytest.raises(NamesError, match="claimed by both"):
        load_names(path)


@pytest.mark.parametrize(
    "body",
    [
        ["not", "a", "mapping"],
        {"names": {"A": []}},
        {"book": "", "names": {"A": []}},
        {"book": "b", "names": ["A"]},
        {"book": "b", "names": {"A": "x"}},
        {"book": "b", "names": {"A": [""]}},
    ],
)
def test_malformed_names_file_is_refused(tmp_path: Path, body: object) -> None:
    with pytest.raises(NamesError):
        load_names(_write(tmp_path, body))


def test_missing_file_is_refused(tmp_path: Path) -> None:
    with pytest.raises(NamesError, match="cannot read"):
        load_names(tmp_path / "absent.yaml")


def test_committed_pride_and_prejudice_names_load() -> None:
    lookup = load_names(REAL_NAMES, book="pride-and-prejudice")
    assert canonicalize("Miss Bingley", lookup) == "Caroline Bingley"
    assert canonicalize("Mr. Bingley", lookup) == "Charles Bingley"
    assert canonicalize("Lizzy", lookup) == "Elizabeth Bennet"
    assert canonicalize("Miss Bennet", lookup) == "Jane Bennet"
    assert canonicalize("mrs. bennet", lookup) == "Mrs. Bennet"
    assert canonicalize("Mr. Bennet", lookup) == "Mr. Bennet"


def test_generic_voices_accept_their_display_names(tmp_path: Path) -> None:
    lookup = load_names(_write(tmp_path, {"book": "b", "names": {"A": []}}))
    assert canonicalize("an unnamed man", lookup) == "default_male"
    assert canonicalize(" An Unnamed Woman ", lookup) == "default_female"
    assert display_name("default_male") == "an unnamed man"
    assert display_name("default_female") == "an unnamed woman"
    assert display_name("Elizabeth Bennet") == "Elizabeth Bennet"


def test_names_file_cannot_claim_a_generic_display_name(tmp_path: Path) -> None:
    path = _write(tmp_path, {"book": "b", "names": {"Mr. X": ["an unnamed man"]}})
    with pytest.raises(NamesError, match="claimed by both"):
        load_names(path)
