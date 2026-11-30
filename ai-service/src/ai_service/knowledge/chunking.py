"""Split reference texts and control catalogues into chunks for the knowledge base.

Markdown format (one file per law or guide):

    ---
    source: "Decreto-Lei n.º 125/2025"
    ---
    ## artigo 27.º — Medidas de gestão de riscos de cibersegurança
    Texto do artigo…

Each ``## `` section gives one or more chunks with reference ``"<source>, <heading up to ' — '>"`` (for example
``"Decreto-Lei n.º 125/2025, artigo 27.º"``). Text before the first section is ignored.

In a catalogue, each entry of ``requirements`` gives one or more chunks with its own ``reference``.

The embedding model reads only its first ``max_tokens`` tokens of each text (128 for the current model, about 400
characters of Portuguese) and drops the rest. So a text over the ChunkLimit is split into several chunks with the same
reference: on sentence ends and line breaks, then on spaces for a sentence that is still too long. Consecutive chunks
share one short sentence, so a statement split across two chunks can be found from either.

Chunk ids are ``"<name>#<n>"``, numbered in file order, so they stay the same between runs: the file stem for a
markdown source, and the catalogue's folder relative to ``frameworks/`` (``nis2-qnrcs/v1``) for a catalogue.
"""

from __future__ import annotations

import re
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path

import yaml

_FRONT_MATTER = "---"
_HEADING = "## "
_TITLE_SEPARATOR = " — "
# Sentence end (punctuation then space) or line break: the places a long text is split first.
_BREAK = re.compile(r"(?<=[.;:!?])[ \t]+|\n+")
# A sentence repeated at the start of the next chunk must be short, or the chunks would mostly repeat each other.
_OVERLAP_FRACTION = 3


@dataclass(frozen=True)
class ChunkLimit:
    """Longest chunk allowed, measured by ``length`` (characters, or the embedding model's tokens)."""

    max_len: int
    length: Callable[[str], int] = len

    def fits(self, text: str) -> bool:
        return self.length(text) <= self.max_len


@dataclass(frozen=True)
class Chunk:
    id: str
    reference: str
    text: str


def chunk_markdown(path: Path, limit: ChunkLimit) -> list[Chunk]:
    source, body = _split_front_matter(path)
    chunks: list[Chunk] = []
    for heading, text in _sections(body):
        reference = f"{source}, {heading.split(_TITLE_SEPARATOR, 1)[0].strip()}"
        # Every piece starts with the heading, so a piece from the middle of an article still says what it is about.
        titled = ChunkLimit(limit.max_len, lambda piece, h=heading: limit.length(f"{h}\n{piece}"))
        for piece in split_text(text, titled):
            chunks.append(Chunk(id=f"{path.stem}#{len(chunks)}", reference=reference, text=f"{heading}\n{piece}"))
    return chunks


def chunk_catalogue(path: Path, name: str, limit: ChunkLimit) -> list[Chunk]:
    """Chunks of a catalogue's requirements. ``name`` must be unique among sources, e.g. ``nis2-qnrcs/v1``."""
    data = yaml.safe_load(path.read_text(encoding="utf-8"))
    requirements = data.get("requirements") if isinstance(data, dict) else None
    if not isinstance(requirements, list):
        raise ValueError(f"{path}: no 'requirements' list")
    chunks: list[Chunk] = []
    for requirement in requirements:
        for piece in split_text(requirement["text"].strip(), limit):
            chunks.append(Chunk(id=f"{name}#{len(chunks)}", reference=requirement["reference"], text=piece))
    return chunks


def split_text(text: str, limit: ChunkLimit) -> list[str]:
    """``text`` as pieces that each fit ``limit``, in order, with a short overlap between neighbours."""
    if limit.fits(text):
        return [text]
    units: list[tuple[str, str]] = []  # (separator before it, text)
    for separator, sentence in _sentences(text):
        if limit.fits(sentence):
            units.append((separator, sentence))
        else:
            words = _split_words(sentence, limit)
            units.extend([(separator, words[0])] + [(" ", w) for w in words[1:]])

    pieces: list[str] = []
    current: list[tuple[str, str]] = []
    for unit in units:
        if not current or limit.fits(_join([*current, unit])):
            current.append(unit)
            continue
        pieces.append(_join(current))
        overlap = current[-1]
        short = limit.length(overlap[1]) * _OVERLAP_FRACTION <= limit.max_len
        current = [overlap, unit] if short and len(current) > 1 and limit.fits(_join([overlap, unit])) else [unit]
    pieces.append(_join(current))
    return pieces


def _sentences(text: str) -> list[tuple[str, str]]:
    """Sentences and lines of ``text``, each with the separator that came before it (a space or a line break)."""
    result: list[tuple[str, str]] = []
    position = 0
    separator = ""
    for match in _BREAK.finditer(text):
        sentence = text[position : match.start()].strip()
        if sentence:
            result.append((separator, sentence))
            separator = ""
        separator = "\n" if "\n" in match.group() or separator == "\n" else " "
        position = match.end()
    tail = text[position:].strip()
    if tail:
        result.append((separator, tail))
    return result


def _split_words(sentence: str, limit: ChunkLimit) -> list[str]:
    """A sentence too long for ``limit``, packed word by word; a single word too long is cut where it fits."""
    pieces: list[str] = []
    current = ""
    for word in sentence.split():
        candidate = f"{current} {word}" if current else word
        if limit.fits(candidate):
            current = candidate
            continue
        if current:
            pieces.append(current)
        while not limit.fits(word):
            cut = _longest_prefix(word, limit)
            pieces.append(word[:cut])
            word = word[cut:]
        current = word
    if current:
        pieces.append(current)
    return pieces


def _longest_prefix(word: str, limit: ChunkLimit) -> int:
    low, high = 1, len(word)  # at least one character, so the loop in _split_words always advances
    while low < high:
        middle = (low + high + 1) // 2
        if limit.fits(word[:middle]):
            low = middle
        else:
            high = middle - 1
    return low


def _join(units: list[tuple[str, str]]) -> str:
    return "".join(separator + text for separator, text in units).strip()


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
