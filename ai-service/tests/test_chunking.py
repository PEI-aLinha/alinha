from pathlib import Path

import pytest

from ai_service.knowledge.chunking import MAX_CHUNK_CHARS, chunk_catalogue, chunk_markdown

REPO = Path(__file__).resolve().parents[2]


def write(directory: Path, name: str, content: str) -> Path:
    path = directory / name
    path.write_text(content, encoding="utf-8")
    return path


def test_markdown_section_becomes_chunk_with_reference(tmp_path):
    md = write(tmp_path, "rjc.md", '---\nsource: "Decreto-Lei n.º 125/2025"\n---\n'
               "## artigo 27.º — Medidas\nAs entidades adotam medidas.\n")
    [c] = chunk_markdown(md)
    assert c.reference == "Decreto-Lei n.º 125/2025, artigo 27.º"
    assert c.text.startswith("As entidades adotam medidas.")
    assert c.id == "rjc#0"


def test_each_section_is_its_own_chunk(tmp_path):
    md = write(tmp_path, "rjc.md", '---\nsource: "DL 125/2025"\n---\n'
               "## artigo 1.º — Objeto\nUm.\n\n## artigo 2.º — Âmbito\nDois.\n")
    chunks = chunk_markdown(md)
    assert [c.reference for c in chunks] == ["DL 125/2025, artigo 1.º", "DL 125/2025, artigo 2.º"]
    assert [c.id for c in chunks] == ["rjc#0", "rjc#1"]


def test_long_section_is_split_keeping_reference(tmp_path):
    paragraphs = "\n\n".join(("x" * 799 + ".") for _ in range(3))
    md = write(tmp_path, "rjc.md", '---\nsource: "DL 125/2025"\n---\n'
               f"## artigo 27.º — Medidas\n{paragraphs}\n")
    chunks = chunk_markdown(md)
    assert len(chunks) >= 2
    assert all(len(c.text) <= MAX_CHUNK_CHARS for c in chunks)
    assert {c.reference for c in chunks} == {"DL 125/2025, artigo 27.º"}
    assert len({c.id for c in chunks}) == len(chunks)


def test_markdown_without_source_is_rejected(tmp_path):
    md = write(tmp_path, "rjc.md", "## artigo 27.º — Medidas\nTexto.\n")
    with pytest.raises(ValueError):
        chunk_markdown(md)


def test_catalogue_requirement_becomes_chunk():
    chunks = chunk_catalogue(REPO / "frameworks/nis2-qnrcs/v1/catalogue.yaml")
    c = next(c for c in chunks if c.reference == "Regulamento 756/2026, anexos I e III, GR.CO-3")
    assert "requisitos legais" in c.text
    assert c.id.startswith("catalogue#")