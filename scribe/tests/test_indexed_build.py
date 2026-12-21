# SPDX-License-Identifier: AGPL-3.0-or-later

import json
from pathlib import Path

import pytest

from build import compare_bundles, plan_build, run_build
from draft import run_draft
from draft_store import IndexedChapters, write_script
from test_build import FakeEngine, _make_epub, _needs_ffmpeg


@pytest.fixture
def chapter_reads(monkeypatch):
    reads = []
    get = IndexedChapters.__getitem__

    def record(rows, index):
        row = get(rows, index)
        if isinstance(index, int):
            reads.append(row["chapter"])
        return row

    monkeypatch.setattr(IndexedChapters, "__getitem__", record)
    return reads


def test_plan_reads_only_chapters_covering_pages(tmp_path: Path, chapter_reads):
    source = _make_epub(tmp_path / "book.epub", ["One", "Two", "Three"])
    draft = run_draft(source, work_root=tmp_path)
    path = draft.work_dir / "script.json"
    metadata = json.loads(path.read_bytes())
    chapters = metadata.pop("chapters")
    for chapter in chapters:
        for block in chapter["blocks"]:
            for sentence in block.get("sentences", []):
                sentence["page"] = chapter["chapter"] * 10
    write_script(path, metadata, chapters)

    plan = plan_build(source, work_root=tmp_path, pages="19-21", engine=FakeEngine())
    assert plan.selected_chapters == [2]
    assert plan.source_chapters_total == 3
    assert chapter_reads == [2]


def test_indexed_range_matches_legacy_and_resumes(tmp_path: Path, chapter_reads):
    _needs_ffmpeg()
    source = _make_epub(tmp_path / "book.epub", ["One", "Two", "Three", "Four"])
    root = tmp_path / "indexed"
    draft = run_draft(source, work_root=root)
    legacy = tmp_path / "legacy" / draft.book_id
    legacy.mkdir(parents=True)
    for name in ("script.json", "cast.yaml"):
        (legacy / name).write_bytes((draft.work_dir / name).read_bytes())

    options = dict(chapters="2,4", show_progress=False, strict=True)
    expected = run_build(
        source, work_root=legacy.parent, out_dir=tmp_path / "old", engine=FakeEngine(), **options
    )
    assert chapter_reads == []
    for attempt in range(2):
        plan = plan_build(source, work_root=root, chapters="2,4", engine=FakeEngine())
        assert plan.selected_chapters == [2, 4]
        assert plan.source_chapters_total == 4
        assert plan.cached_chapters == 2 * attempt
        assert chapter_reads == [2, 4]
        chapter_reads.clear()

        actual = run_build(
            source,
            work_root=root,
            out_dir=tmp_path / f"new-{attempt}",
            engine=FakeEngine(),
            **options,
        )
        assert chapter_reads == [2, 4]
        chapter_reads.clear()
        assert actual.source_chapters_total == 4
        assert actual.skipped == 2 * attempt
        assert compare_bundles(expected.bundle_dir, actual.bundle_dir) == []
