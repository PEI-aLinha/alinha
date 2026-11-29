"""Split reference texts and control catalogues into chunks for the knowledge base.

Markdown format (one file per law or guide):

    ---
    source: "Decreto-Lei n.º 125/2025"
    ---
    ## artigo 27.º — Medidas de gestão de riscos de cibersegurança
    Texto do artigo…

Each ``## `` section is one chunk, with reference ``"<source>, <heading up to ' — '>"``
(for example ``"Decreto-Lei n.º 125/2025, artigo 27.º"``). A section longer than MAX_CHUNK_CHARS is
split on blank lines into several chunks with the same reference. Text before the first section is ignored.

In a catalogue, each entry of ``requirements`` is one chunk with its own ``reference`` and ``text``.

Chunk ids are ``"<file stem>#<n>"``, numbered in file order, so they stay the same between runs.
"""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

import yaml

MAX_CHUNK_CHARS = 1500

_FRONT_MATTER = "---"
_HEADING = "## "
_TITLE_SEPARATOR = " — "


@dataclass(frozen=True)
class Chunk:
    id: str
    reference: str
    text: str


def chunk_markdown(path: Path) -> list[Chunk]:
    source, body = _split_front_matter(path)
    chunks: list[Chunk] = []
    for heading, text in _sections(body):
        reference = f"{source}, {heading.split(_TITLE_SEPARATOR, 1)[0].strip()}"
        for piece in _split_long(text):
            chunks.append(Chunk(id=f"{path.stem}#{len(chunks)}", reference=reference, text=piece))
    return chunks


def chunk_catalogue(path: Path) -> list[Chunk]:
    data = yaml.safe_load(path.read_text(encoding="utf-8"))
    requirements = data.get("requirements") if isinstance(data, dict) else None
    if not isinstance(requirements, list):
        raise ValueError(f"{path}: no 'requirements' list")
    return [
        Chunk(id=f"{path.stem}#{n}", reference=r["reference"], text=r["text"].strip())
        for n, r in enumerate(requirements)
    ]


def _split_front_matter(path: Path) -> tuple[str, str]:
    lines = path.read_text(encoding="utf-8").splitlines()
    if not lines or lines[0].strip() != _FRONT_MATTER:
        raise ValueError(f"{path}: missing front matter with 'source'")
    try:
        end = lines.index(_FRONT_MATTER, 1)
    except ValueError:
        raise ValueError(f"{path}: front matter is not closed") from None
    meta = yaml.safe_load("\n".join(lines[1:end])) or {}
    source = meta.get("source") if isinstance(meta, dict) else None
    if not isinstance(source, str) or not source.strip():
        raise ValueError(f"{path}: front matter has no 'source'")
    return source.strip(), "\n".join(lines[end + 1 :])


def _sections(body: str) -> list[tuple[str, str]]:
    sections: list[tuple[str, list[str]]] = []
    for line in body.splitlines():
        if line.startswith(_HEADING):
            sections.append((line[len(_HEADING) :].strip(), []))
        elif sections:
            sections[-1][1].append(line)
    joined = ((heading, "\n".join(lines).strip()) for heading, lines in sections)
    return [(heading, text) for heading, text in joined if text]


def _split_long(text: str) -> list[str]:
    if len(text) <= MAX_CHUNK_CHARS:
        return [text]
    pieces: list[str] = []
    current = ""
    for paragraph in (p.strip() for p in text.split("\n\n")):
        if not paragraph:
            continue
        candidate = f"{current}\n\n{paragraph}" if current else paragraph
        if len(candidate) <= MAX_CHUNK_CHARS:
            current = candidate
            continue
        if current:
            pieces.append(current)
        # A single paragraph over the limit is cut at the limit, so no chunk is ever too long.
        while len(paragraph) > MAX_CHUNK_CHARS:
            pieces.append(paragraph[:MAX_CHUNK_CHARS])
            paragraph = paragraph[MAX_CHUNK_CHARS:]
        current = paragraph
    if current:
        pieces.append(current)
    return pieces