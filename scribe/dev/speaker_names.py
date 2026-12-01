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

"""Canonical speaker names for the dev gold (V4 Casting CA7, dev-only).

A names map is a hand-written YAML file in `spec/fixtures/speakers-gold/names/`:
`book` plus `names: {canonical: [variant, ...]}`. Unlike cast.yaml aliases, which can
merge different people, every spelling here is chosen by hand. `load_names` builds a
lookup from each casefolded spelling to its canonical name; `canonicalize` applies it.
The library never imports this module.
"""

from __future__ import annotations

from collections.abc import Mapping
from pathlib import Path

import yaml


#: Generic voices the pipeline renders (D-040) and the plain phrases a reviewer writes for them.
#: Reserved in every names map, so "an unnamed man" needs no per-book entry.
GENERIC_SPELLINGS: dict[str, str] = {
    "an unnamed man": "default_male",
    "an unnamed woman": "default_female",
}
_GENERIC_DISPLAY = {canonical: spelling for spelling, canonical in GENERIC_SPELLINGS.items()}


class NamesError(ValueError):
    """A names map is unreadable, malformed, for another book, or ambiguous."""


def load_names(path: Path | str, book: str | None = None) -> dict[str, str]:
    """Return `{casefolded spelling: canonical name}` for the map at `path`.

    When `book` is given the file must name that book. Raises :class:`NamesError`
    for a bad file or a spelling that two canonical names both claim.
    """
    source = Path(path)
    try:
        raw = yaml.safe_load(source.read_text(encoding="utf-8"))
    except (OSError, yaml.YAMLError) as exc:
        raise NamesError(f"{source.name}: cannot read names map ({exc})") from exc
    if (
        not isinstance(raw, dict)
        or not isinstance(raw.get("book"), str)
        or not raw["book"].strip()
        or not isinstance(raw.get("names"), dict)
    ):
        raise NamesError(f"{source.name}: needs a 'book' string and a 'names' mapping")
    file_book = raw["book"].strip()
    if book is not None and file_book != book:
        raise NamesError(f"{source.name}: names are for book {file_book!r}, not {book!r}")
    lookup: dict[str, str] = {
        spelling.casefold(): canonical for spelling, canonical in GENERIC_SPELLINGS.items()
    }
    for canonical, variants in raw["names"].items():
        if not isinstance(canonical, str) or not canonical.strip():
            raise NamesError(f"{source.name}: canonical names must be non-empty strings")
        if variants is None:
            variants = []
        if not isinstance(variants, list) or not all(
            isinstance(v, str) and v.strip() for v in variants
        ):
            raise NamesError(f"{source.name}: variants of {canonical!r} must be a list of strings")
        name = canonical.strip()
        for spelling in [name, *(v.strip() for v in variants)]:
            owner = lookup.setdefault(spelling.casefold(), name)
            if owner != name:
                raise NamesError(
                    f"{source.name}: {spelling!r} is claimed by both {owner!r} and {name!r}"
                )
    return lookup


def display_name(canonical: str) -> str:
    """How a reviewer sees a candidate: a generic voice as its plain phrase, a name unchanged."""
    return _GENERIC_DISPLAY.get(canonical, canonical)


def canonicalize(name: str, lookup: Mapping[str, str]) -> str:
    """The canonical name for `name` (strip, then casefold match); unknown names stay stripped."""
    stripped = name.strip()
    return lookup.get(stripped.casefold(), stripped)
