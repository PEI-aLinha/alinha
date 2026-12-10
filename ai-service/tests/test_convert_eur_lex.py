"""convert_eur_lex.py: synthetic XHTML in the EUR-Lex shape, and the committed sources it produced."""

from __future__ import annotations

import re
from pathlib import Path

import pytest

from convert_eur_lex import convert, main

SOURCES = Path(__file__).resolve().parents[1] / "knowledge" / "sources"

XHTML = """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml"><body>
<div class="eli-subdivision" id="rct_1"><p class="oj-normal">(1) Considerando que não se indexa.</p></div>
<div class="eli-subdivision" id="art_1">
  <p class="oj-ti-art">Artigo 1.<span class="oj-super">o</span></p>
  <div class="eli-title"><p class="oj-sti-art">Objeto</p></div>
  <div id="001.001"><p class="oj-normal">1.   Primeiro n.<span class="oj-super">o</span> 2 <a href="#n"><span class="oj-super oj-note-tag">1</span></a>.</p></div>
  <div id="001.002"><p class="oj-normal">2.   Segundo:</p>
    <table><tbody><tr><td><p class="oj-normal">a)</p></td><td><p class="oj-normal">Alínea a;</p>
      <table><tbody><tr><td><p class="oj-normal">i)</p></td><td><p class="oj-normal">sub i</p></td></tr></tbody></table></td></tr></tbody></table>
    <table><tbody><tr><td><p class="oj-normal">b)</p></td><td><p class="oj-normal">Alínea b.</p></td></tr></tbody></table>
  </div>
</div>
<div class="eli-subdivision" id="art_2"><p class="oj-ti-art">Artigo 2.<span class="oj-super">o</span></p>
  <div class="eli-title"><p class="oj-sti-art">Âmbito</p></div><p class="oj-normal">Texto simples.</p></div>
<div class="eli-container" id="anx_I"><p class="oj-doc-ti">ANEXO I</p><p class="oj-doc-ti">Lista</p>
  <p class="oj-normal">Corpo do anexo.</p></div>
</body></html>"""


@pytest.fixture
def converted(tmp_path: Path) -> tuple[str, dict[str, int]]:
    path = tmp_path / "in.xhtml"
    path.write_text(XHTML, encoding="utf-8")
    return convert(path, "Teste (UE) 1/2000")


def test_headings_counts_and_front_matter(converted) -> None:
    text, counts = converted
    assert counts == {"articles": 2, "annexes": 1}
    assert text.startswith('---\nsource: "Teste (UE) 1/2000"\n---\n')
    assert re.findall(r"^## .*$", text, re.M) == ["## art. 1.º — Objeto", "## art. 2.º — Âmbito", "## anexo I — Lista"]
    assert "Considerando" not in text  # recitals are not indexed


def test_paragraphs_items_and_footnotes(converted) -> None:
    text, _ = converted
    assert "1 - Primeiro n.º 2." in text  # number format, ordinal sign, footnote marker dropped
    assert "2 - Segundo:\n\na) Alínea a;\n\ni) sub i\n\nb) Alínea b." in text  # nested item once, in order


def test_main_writes_file(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    src, out = tmp_path / "in.xhtml", tmp_path / "out.md"
    src.write_text(XHTML, encoding="utf-8")
    assert main([str(src), "Teste (UE) 1/2000", str(out)]) == 0
    assert out.read_text(encoding="utf-8").count("\n## ") == 3
    assert "2 articles, 1 annexes" in capsys.readouterr().out
    assert main(["only-one"]) == 2


def test_article_without_text_is_an_error(tmp_path: Path) -> None:
    path = tmp_path / "in.xhtml"
    path.write_text(
        '<html xmlns="http://www.w3.org/1999/xhtml"><div id="art_1"><p class="oj-ti-art">Artigo 1.º</p></div></html>',
        encoding="utf-8",
    )
    with pytest.raises(ValueError, match="no text"):
        convert(path, "X")


def sections(name: str) -> dict[str, str]:
    body = (SOURCES / name).read_text(encoding="utf-8")
    parts = re.split(r"^## ", body, flags=re.M)[1:]
    return {p.split("\n", 1)[0]: p.split("\n", 1)[1].strip() for p in parts}


def test_rgpd_source() -> None:
    found = sections("rgpd-2016-679.md")
    articles = [h for h in found if h.startswith("art. ")]
    assert len(articles) == 99 and len(found) == 99
    assert all(found.values())  # no empty section
    assert 'source: "RGPD (UE) 2016/679"' in (SOURCES / "rgpd-2016-679.md").read_text(encoding="utf-8")
    heading = "art. 33.º — Notificação de uma violação de dados pessoais à autoridade de controlo"
    assert "até 72 horas" in found[heading]
    assert any(h.startswith("art. 28.º — Subcontratante") for h in found)


def test_ai_act_source() -> None:
    found = sections("ai-act-2024-1689.md")
    assert len([h for h in found if h.startswith("art. ")]) == 113
    annexes = [h.split(" — ")[0] for h in found if h.startswith("anexo ")]
    assert annexes == [f"anexo {n}" for n in "I II III IV V VI VII VIII IX X XI XII XIII".split()]
    assert all(found.values())
    assert "Práticas de IA proibidas" in next(h for h in found if h.startswith("art. 5.º"))
    assert "Obrigações de transparência" in next(h for h in found if h.startswith("art. 50.º"))
    assert "Sistemas de IA de risco elevado" in next(h for h in found if h.startswith("anexo III"))
