"""Convert an EUR-Lex XHTML regulation (Portuguese, Official Journal format) into a knowledge/sources/*.md file.

    python -I scripts/convert_eur_lex.py RGPD.xhtml "RGPD (UE) 2016/679" knowledge/sources/rgpd-2016-679.md
    python -I scripts/convert_eur_lex.py IA.xhtml "AI Act (UE) 2024/1689" knowledge/sources/ai-act-2024-1689.md

(Equivalent: ``--all RGPD.xhtml IA.xhtml`` writes both files to knowledge/sources/.) Standard library only, no network:
download the "formatted XHTML" of the act from eur-lex.europa.eu yourself. The input is untrusted data and is only
parsed, never executed.

Output follows the other sources (see chunking.py): front matter with ``source``, then one ``## art. N.º — Título``
section per enacting article and one ``## anexo III — Título`` section per annex, so the references read
``RGPD (UE) 2016/679, art. 33.º`` and ``AI Act (UE) 2024/1689, anexo III``. Numbered paragraphs become ``1 - ...`` and
lettered items stay ``a) ...``, one per paragraph.

The recitals (considerandos) and the preamble are NOT indexed: they explain the act but are not the legal obligations,
and a draft must cite what the law requires. Footnote markers and the footnotes themselves are dropped.
"""

from __future__ import annotations

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

XHTML = "{http://www.w3.org/1999/xhtml}"
_ARTICLE_ID = re.compile(r"^art_(\d+)$")
_ANNEX_ID = re.compile(r"^anx_([IVXL]+)$")
_SUPERSCRIPT = {"o": "º", "a": "ª"}
_PARAGRAPH_NUMBER = re.compile(r"^(\d+)\.\s+(?=\S)")
_SPACES = re.compile(r"\s+")
_SPACE_BEFORE_PUNCTUATION = re.compile(r" +(?=[,.;:])")  # left behind by a dropped footnote marker

SOURCES = Path(__file__).resolve().parents[1] / "knowledge" / "sources"
OUTPUTS = (
    ("rgpd-2016-679.md", "RGPD (UE) 2016/679"),
    ("ai-act-2024-1689.md", "AI Act (UE) 2024/1689"),
)


def _name(el: ET.Element) -> str:
    return el.tag.removeprefix(XHTML)


def _classes(el: ET.Element) -> set[str]:
    return set(el.get("class", "").split())


def _is_footnote(el: ET.Element) -> bool:
    classes = _classes(el)
    if "oj-note" in classes or "oj-note-tag" in classes:
        return True
    return _name(el) == "a" and any("oj-note-tag" in _classes(c) for c in el)


def inline_text(el: ET.Element) -> str:
    """Text of an element: ordinal superscripts as º/ª, footnote markers dropped, whitespace collapsed."""
    parts: list[str] = []

    def walk(node: ET.Element) -> None:
        if node.text:
            parts.append(node.text)
        for child in node:
            if _is_footnote(child):
                pass
            elif "oj-super" in _classes(child):
                text = (child.text or "").strip()
                parts.append(_SUPERSCRIPT.get(text, text))
            else:
                walk(child)
            if child.tail:
                parts.append(child.tail)

    walk(el)
    return _SPACE_BEFORE_PUNCTUATION.sub("", _SPACES.sub(" ", "".join(parts)).strip())


def _cell_lines(cell: ET.Element) -> list[str]:
    lines = blocks(cell)
    if not lines:
        text = inline_text(cell)
        lines = [text] if text else []
    return lines


def _table_lines(table: ET.Element) -> list[str]:
    """One line per list item: the marker cell ('a)', '1)', '—') then its text; nested lists follow as lines."""
    lines: list[str] = []
    rows = [tr for section in table if _name(section) == "tbody" for tr in section if _name(tr) == "tr"]
    for row in rows:  # direct rows only: a nested list is rendered by its cell
        cells = [_cell_lines(td) for td in row if _name(td) == "td"]
        cells = [c for c in cells if c]
        if not cells:
            continue
        if len(cells) == 1:
            lines.extend(cells[0])
            continue
        marker, body = cells[0][0], [line for cell in cells[1:] for line in cell]
        lines.append(f"{marker} {body[0]}".strip())
        lines.extend(body[1:])
    return lines


def blocks(el: ET.Element, top: bool = False) -> list[str]:
    """Paragraph-like lines of the children of ``el``, in order. ``top``: numbered paragraphs become '1 - '."""
    lines: list[str] = []
    for child in el:
        name, classes = _name(child), _classes(child)
        if _is_footnote(child) or "eli-title" in classes or "oj-ti-art" in classes or "oj-doc-ti" in classes:
            continue
        if name == "table":
            lines.extend(_table_lines(child))
        elif name == "p":
            text = inline_text(child)
            if top:
                text = _PARAGRAPH_NUMBER.sub(r"\1 - ", text)
            if text:
                lines.append(text)
        elif name in ("div", "span", "ul", "ol", "li", "blockquote"):
            lines.extend(blocks(child, top=top and name == "div"))
    return lines


def _section(heading: str, lines: list[str]) -> str:
    return f"## {heading}\n\n" + "\n\n".join(lines) + "\n"


def convert(xhtml: Path, source: str) -> tuple[str, dict[str, int]]:
    """The markdown of the act and the counts: ``{"articles": n, "annexes": n}``."""
    # A developer runs this by hand on the act downloaded from EUR-Lex; it is not part of the service image, and
    # expat does not resolve external entities.
    root = ET.parse(xhtml).getroot()  # nosemgrep: python.lang.security.use-defused-xml-parse.use-defused-xml-parse
    sections: list[str] = []
    counts = {"articles": 0, "annexes": 0}
    for el in root.iter():
        ident = el.get("id", "")
        if (m := _ARTICLE_ID.match(ident)) and _name(el) == "div":
            title_el = next((e for e in el.iter() if "oj-sti-art" in _classes(e)), None)
            title = inline_text(title_el) if title_el is not None else ""
            heading = f"art. {m.group(1)}.º" + (f" — {title}" if title else "")
            counts["articles"] += 1
        elif (m := _ANNEX_ID.match(ident)) and _name(el) == "div":
            titles = [inline_text(p) for p in el if "oj-doc-ti" in _classes(p)]
            subtitle = " ".join(t for t in titles[1:] if t)
            heading = f"anexo {m.group(1)}" + (f" — {subtitle}" if subtitle else "")
            counts["annexes"] += 1
        else:
            continue
        lines = blocks(el, top=True)
        if not lines:
            raise ValueError(f"{xhtml}: {heading} has no text")
        sections.append(_section(heading, lines))
    escaped = source.replace("\\", "\\\\").replace('"', '\\"')
    return f'---\nsource: "{escaped}"\n---\n\n' + "\n".join(sections), counts


def main(argv: list[str]) -> int:
    if len(argv) == 3 and argv[0] != "--all":
        inputs = [(Path(argv[0]), argv[1], Path(argv[2]))]
    elif len(argv) == 3 and argv[0] == "--all":
        inputs = [(Path(p), label, SOURCES / name) for p, (name, label) in zip(argv[1:], OUTPUTS, strict=True)]
    else:
        print(__doc__, file=sys.stderr)
        return 2
    for xhtml, source, out in inputs:
        text, counts = convert(xhtml, source)
        out.write_text(text, encoding="utf-8")
        print(f"{out}: {counts['articles']} articles, {counts['annexes']} annexes")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
