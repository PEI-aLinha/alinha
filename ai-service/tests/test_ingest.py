import json
from pathlib import Path

import pytest

from ingest import CATALOGUES, INDEX_DIR, SOURCES_DIR, collect_chunks, source_files, sources_sha256

MD = '---\nsource: "Decreto-Lei n.º 125/2025"\n---\n## artigo 27.º — Medidas\nAs entidades adotam medidas.\n'


def test_collect_chunks_reads_markdown_and_catalogue(tmp_path):
    (tmp_path / "rjc.md").write_text(MD, encoding="utf-8")
    chunks = collect_chunks(tmp_path, CATALOGUES)
    references = {c.reference for c in chunks}
    assert "Decreto-Lei n.º 125/2025, artigo 27.º" in references
    assert "Regulamento 756/2026, anexos I e III, GR.CO-3" in references


def test_collect_chunks_rejects_duplicate_ids(tmp_path):
    (tmp_path / "catalogue.md").write_text(MD, encoding="utf-8")  # same stem as catalogue.yaml
    with pytest.raises(ValueError, match="duplicate"):
        collect_chunks(tmp_path, CATALOGUES)


def test_sources_hash_changes_with_content_and_not_with_order(tmp_path):
    a, b = tmp_path / "a.md", tmp_path / "b.md"
    a.write_text("one", encoding="utf-8")
    b.write_text("two", encoding="utf-8")
    before = sources_sha256([a, b])
    assert sources_sha256([b, a]) == before
    b.write_text("two, edited", encoding="utf-8")
    assert sources_sha256([a, b]) != before


def test_index_is_up_to_date():
    manifest = json.loads((INDEX_DIR / "manifest.json").read_text())
    paths = source_files(SOURCES_DIR, CATALOGUES)
    assert manifest["sources_sha256"] == sources_sha256(paths), "run: uv run python scripts/ingest.py"


def test_index_has_every_chunk():
    lines = (INDEX_DIR / "chunks.jsonl").read_text(encoding="utf-8").splitlines()
    manifest = json.loads((INDEX_DIR / "manifest.json").read_text())
    assert manifest["count"] == len(lines) == len(collect_chunks(SOURCES_DIR, CATALOGUES))
    assert manifest["model"].startswith("sentence-transformers/")


def test_ingest_paths_point_inside_ai_service():
    assert SOURCES_DIR.parent.parent == Path(__file__).resolve().parents[1]
