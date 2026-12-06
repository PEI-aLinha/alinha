import json
from pathlib import Path

import pytest
from fakes import HashingEmbedder

import ingest
from ingest import (
    CATALOGUES,
    FRAMEWORKS_DIR,
    INDEX_DIR,
    REFERENCES_FILE,
    SOURCES_DIR,
    collect_chunks,
    model_limit,
    source_files,
    sources_sha256,
)

from ai_service.knowledge.chunking import ChunkLimit
from ai_service.knowledge.index import KnowledgeBase

MD = '---\nsource: "Decreto-Lei n.º 125/2025"\n---\n## artigo 27.º — Medidas\nAs entidades adotam medidas.\n'
WIDE = ChunkLimit(max_len=10_000)


def test_collect_chunks_reads_markdown_and_catalogue(tmp_path):
    (tmp_path / "rjc.md").write_text(MD, encoding="utf-8")
    chunks = collect_chunks(tmp_path, FRAMEWORKS_DIR, CATALOGUES, WIDE)
    references = {c.reference for c in chunks}
    assert "Decreto-Lei n.º 125/2025, artigo 27.º" in references
    assert "Regulamento 756/2026, anexos I e III, GR.CO-3" in references
    assert any(c.id.startswith("nis2-qnrcs/v1#") for c in chunks)


def test_two_versions_of_a_catalogue_do_not_collide(tmp_path):
    for version in ("v1", "v2"):
        (tmp_path / "fw" / version).mkdir(parents=True)
        (tmp_path / "fw" / version / "catalogue.yaml").write_text(
            'requirements:\n  - reference: "R-1"\n    text: "Texto."\n', encoding="utf-8"
        )
    chunks = collect_chunks(tmp_path / "none", tmp_path, ["fw/v1", "fw/v2"], WIDE)
    assert [c.id for c in chunks] == ["fw/v1#0", "fw/v2#0"]


def test_collect_chunks_rejects_duplicate_ids(tmp_path):
    (tmp_path / "sources").mkdir()
    (tmp_path / "sources" / "fw.md").write_text(MD, encoding="utf-8")  # stem "fw", like the catalogue's name
    (tmp_path / "fw").mkdir()
    (tmp_path / "fw" / "catalogue.yaml").write_text(
        'requirements:\n  - reference: "R-1"\n    text: "Texto."\n', encoding="utf-8"
    )
    with pytest.raises(ValueError, match="duplicate"):
        collect_chunks(tmp_path / "sources", tmp_path, ["fw"], WIDE)


def test_sources_hash_changes_with_content_and_not_with_order(tmp_path):
    a, b = tmp_path / "a.md", tmp_path / "b.md"
    a.write_text("one", encoding="utf-8")
    b.write_text("two", encoding="utf-8")
    before = sources_sha256([a, b])
    assert sources_sha256([b, a]) == before
    b.write_text("two, edited", encoding="utf-8")
    assert sources_sha256([a, b]) != before


def test_model_limit_counts_the_embedders_tokens():
    limit = model_limit(HashingEmbedder(max_tokens=5))
    assert limit.fits("um dois três")  # 3 words + 2 special tokens
    assert not limit.fits("um dois três quatro")


def test_main_builds_an_index_that_fits_the_model(tmp_path, capsys):
    sources = tmp_path / "sources"
    sources.mkdir()
    sentences = " ".join(f"As entidades adotam a medida número {n}." for n in range(60))
    (sources / "rjc.md").write_text(MD + f"\n## artigo 28.º — Mais medidas\n{sentences}\n", encoding="utf-8")
    index = tmp_path / "index"
    embedder = HashingEmbedder(max_tokens=40)

    ingest.main(embedder, sources_dir=sources, frameworks_dir=FRAMEWORKS_DIR, catalogues=CATALOGUES, index_dir=index)

    manifest = json.loads((index / "manifest.json").read_text())
    assert manifest["max_tokens"] == 40
    assert manifest["max_chunk_tokens"] <= 40
    assert manifest["sources_sha256"] == sources_sha256(source_files(sources, FRAMEWORKS_DIR, CATALOGUES))
    kb = KnowledgeBase.load(index, embedder)
    assert "Decreto-Lei n.º 125/2025, artigo 28.º" in kb.references
    [hit] = kb.search("medida número 59", k=1, min_score=0.0)
    assert "número 59" in hit.text  # the end of a long article is searchable
    assert "chunks from" in capsys.readouterr().out
    references = json.loads((index / REFERENCES_FILE).read_text(encoding="utf-8"))
    assert references == sorted(set(references))
    assert "Decreto-Lei n.º 125/2025, artigo 28.º" in references


def test_index_is_up_to_date():
    manifest = json.loads((INDEX_DIR / "manifest.json").read_text())
    paths = source_files(SOURCES_DIR, FRAMEWORKS_DIR, CATALOGUES)
    assert manifest["sources_sha256"] == sources_sha256(paths), "run: uv run python scripts/ingest.py"


def test_index_has_every_chunk_whole():
    lines = (INDEX_DIR / "chunks.jsonl").read_text(encoding="utf-8").splitlines()
    manifest = json.loads((INDEX_DIR / "manifest.json").read_text())
    assert manifest["count"] == len(lines)
    assert len({json.loads(line)["id"] for line in lines}) == len(lines)
    assert manifest["model"].startswith("sentence-transformers/")
    # The model drops every token past max_tokens: a longer chunk could never be found by its end.
    assert 0 < manifest["max_chunk_tokens"] <= manifest["max_tokens"]


def test_references_json_lists_every_reference_in_the_index():
    lines = (INDEX_DIR / "chunks.jsonl").read_text(encoding="utf-8").splitlines()
    references = {json.loads(line)["reference"] for line in lines}
    listed = json.loads((INDEX_DIR / REFERENCES_FILE).read_text(encoding="utf-8"))
    assert listed == sorted(references), "run: uv run python scripts/ingest.py"


def test_ingest_paths_point_inside_ai_service():
    assert SOURCES_DIR.parent.parent == Path(__file__).resolve().parents[1]
    assert (FRAMEWORKS_DIR / CATALOGUES[0] / "catalogue.yaml").is_file()
