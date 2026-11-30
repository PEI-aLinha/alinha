from pathlib import Path

import pytest

from ai_service.knowledge.chunking import ChunkLimit, chunk_catalogue, chunk_markdown, split_text

REPO = Path(__file__).resolve().parents[2]
CATALOGUE = REPO / "frameworks/nis2-qnrcs/v1/catalogue.yaml"
WIDE = ChunkLimit(max_len=10_000)


def write(directory: Path, name: str, content: str) -> Path:
    path = directory / name
    path.write_text(content, encoding="utf-8")
    return path


def words(text: str) -> int:
    return len(text.split())


def test_markdown_section_becomes_chunk_with_reference(tmp_path):
    md = write(tmp_path, "rjc.md", '---\nsource: "Decreto-Lei n.º 125/2025"\n---\n'
               "## artigo 27.º — Medidas\nAs entidades adotam medidas.\n")
    [c] = chunk_markdown(md, WIDE)
    assert c.reference == "Decreto-Lei n.º 125/2025, artigo 27.º"
    assert c.text == "artigo 27.º — Medidas\nAs entidades adotam medidas."
    assert c.id == "rjc#0"


def test_each_section_is_its_own_chunk(tmp_path):
    md = write(tmp_path, "rjc.md", '---\nsource: "DL 125/2025"\n---\n'
               "## artigo 1.º — Objeto\nUm.\n\n## artigo 2.º — Âmbito\nDois.\n")
    chunks = chunk_markdown(md, WIDE)
    assert [c.reference for c in chunks] == ["DL 125/2025, artigo 1.º", "DL 125/2025, artigo 2.º"]
    assert [c.id for c in chunks] == ["rjc#0", "rjc#1"]


def test_long_section_is_split_keeping_reference_and_heading(tmp_path):
    sentences = " ".join(f"Frase número {n} sobre medidas." for n in range(40))
    md = write(tmp_path, "rjc.md", f'---\nsource: "DL 125/2025"\n---\n## artigo 27.º — Medidas\n{sentences}\n')
    limit = ChunkLimit(max_len=30, length=words)

    chunks = chunk_markdown(md, limit)

    assert len(chunks) >= 2
    assert all(words(c.text) <= 30 for c in chunks)  # the heading counts towards the limit
    assert all(c.text.startswith("artigo 27.º — Medidas\n") for c in chunks)
    assert {c.reference for c in chunks} == {"DL 125/2025, artigo 27.º"}
    assert len({c.id for c in chunks}) == len(chunks)
    assert "Frase número 39" in chunks[-1].text  # the end of the article is in a chunk too


def test_markdown_without_source_is_rejected(tmp_path):
    md = write(tmp_path, "rjc.md", "## artigo 27.º — Medidas\nTexto.\n")
    with pytest.raises(ValueError):
        chunk_markdown(md, WIDE)


def test_catalogue_requirement_becomes_chunk_named_after_the_catalogue():
    chunks = chunk_catalogue(CATALOGUE, "nis2-qnrcs/v1", WIDE)
    c = next(c for c in chunks if c.reference == "Regulamento 756/2026, anexos I e III, GR.CO-3")
    assert "requisitos legais" in c.text
    assert c.id.startswith("nis2-qnrcs/v1#")


def test_two_catalogue_versions_get_distinct_ids():
    v1 = chunk_catalogue(CATALOGUE, "nis2-qnrcs/v1", WIDE)
    v2 = chunk_catalogue(CATALOGUE, "nis2-qnrcs/v2", WIDE)
    assert not {c.id for c in v1} & {c.id for c in v2}


def test_long_catalogue_text_is_split(tmp_path):
    long_text = " ".join(f"Requisito {n}." for n in range(30))
    catalogue = write(tmp_path, "catalogue.yaml", f'requirements:\n  - reference: "R-1"\n    text: "{long_text}"\n')
    chunks = chunk_catalogue(catalogue, "fw/v1", ChunkLimit(max_len=10, length=words))
    assert len(chunks) > 1
    assert all(words(c.text) <= 10 and c.reference == "R-1" for c in chunks)


def test_catalogue_without_requirements_is_rejected(tmp_path):
    with pytest.raises(ValueError, match="requirements"):
        chunk_catalogue(write(tmp_path, "catalogue.yaml", "controls: []\n"), "fw/v1", WIDE)


def test_short_text_is_one_piece():
    assert split_text("Uma frase.", WIDE) == ["Uma frase."]


def test_split_on_sentences_with_a_short_overlap():
    text = "Um dois. Três quatro. Cinco seis. Sete oito. Nove dez."
    pieces = split_text(text, ChunkLimit(max_len=6, length=words))
    assert pieces == [
        "Um dois. Três quatro. Cinco seis.",
        "Cinco seis. Sete oito. Nove dez.",  # starts with the last sentence of the piece before
    ]


def test_no_overlap_when_the_last_sentence_is_long():
    text = "Um dois três quatro cinco. Seis sete oito nove dez."
    assert split_text(text, ChunkLimit(max_len=6, length=words)) == [
        "Um dois três quatro cinco.",
        "Seis sete oito nove dez.",
    ]


def test_line_breaks_are_kept_and_are_split_points():
    text = "Alíneas:\na) primeira alínea;\nb) segunda alínea;\nc) terceira alínea."
    pieces = split_text(text, ChunkLimit(max_len=6, length=words))
    assert pieces[0] == "Alíneas:\na) primeira alínea;"
    assert all(words(p) <= 6 for p in pieces)
    assert pieces[-1].endswith("c) terceira alínea.")


def test_sentence_too_long_is_split_on_spaces():
    text = " ".join(f"p{n}" for n in range(10))
    assert split_text(text, ChunkLimit(max_len=4, length=words)) == ["p0 p1 p2 p3", "p4 p5 p6 p7", "p8 p9"]


def test_word_too_long_is_cut_where_it_fits():
    pieces = split_text("abc " + "x" * 25, ChunkLimit(max_len=10))
    assert pieces == ["abc", "x" * 10, "x" * 10, "x" * 5]
    assert all(len(p) <= 10 for p in pieces)
