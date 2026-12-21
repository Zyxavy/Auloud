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

from text.attribution import attribute_quotes
from text.nlp import load_model
from text.speakers import QuoteContext


def test_repeated_tags_share_parses_only_within_chapter() -> None:
    model = load_model()
    batches = []

    class RecordingModel:
        def pipe(self, texts):
            batches.append(list(texts))
            return model.pipe(batches[-1])

    contexts = [
        QuoteContext(chapter, block, 1, "Hello,", block_text=f'"Hello," {name} said.')
        for chapter in (1, 2)
        for block, name in enumerate(("Alice", "Bob", "Alice"), start=1)
    ]
    results = attribute_quotes(contexts, nlp=RecordingModel())
    assert [att.speaker for att in results] == ["Alice", "Bob", "Alice"] * 2
    assert results == attribute_quotes(contexts, nlp=lambda text: model(text))
    assert batches == [["Alice said.", "Bob said."]] * 2
