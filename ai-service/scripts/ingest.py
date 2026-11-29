"""Build the knowledge index from the reference texts and the control catalogues.

Run from ai-service/ after changing a file in knowledge/sources/ or a catalogue:

    uv run python scripts/ingest.py

It writes knowledge/index/ (chunks.jsonl, embeddings.npy, manifest.json), which is committed. The manifest keeps a
hash of the sources, and tests/test_ingest.py fails while the index is older than them.
"""

from __future__ import annotations

import hashlib
from pathlib import Path

from ai_service.knowledge.chunking import Chunk, chunk_catalogue, chunk_markdown
from ai_service.knowledge.embedder import SentenceTransformerEmbedder
from ai_service.knowledge.index import KnowledgeBase

AI = Path(__file__).resolve().parents[1]
REPO = AI.parent
SOURCES_DIR = AI / "knowledge" / "sources"
INDEX_DIR = AI / "knowledge" / "index"
CATALOGUES = [REPO / "frameworks/nis2-qnrcs/v1/catalogue.yaml"]


def source_files(sources_dir: Path, catalogues: list[Path]) -> list[Path]:
    return sorted(sources_dir.glob("*.md")) + list(catalogues)


def sources_sha256(paths: list[Path]) -> str:
    """Hash of every source file (name and bytes), in name order, so the result does not depend on the caller."""
    digest = hashlib.sha256()
    for path in sorted(paths, key=lambda p: (p.name, str(p))):
        digest.update(path.name.encode() + b"\0")
        digest.update(path.read_bytes())
        digest.update(b"\0")
    return digest.hexdigest()


def collect_chunks(sources_dir: Path, catalogues: list[Path]) -> list[Chunk]:
    chunks: list[Chunk] = []
    for path in sorted(sources_dir.glob("*.md")):
        chunks.extend(chunk_markdown(path))
    for path in catalogues:
        chunks.extend(chunk_catalogue(path))
    ids = [c.id for c in chunks]
    duplicates = sorted({i for i in ids if ids.count(i) > 1})
    if duplicates:
        raise ValueError(f"duplicate chunk ids (two sources with the same file name?): {', '.join(duplicates)}")
    return chunks


def main() -> None:
    paths = source_files(SOURCES_DIR, CATALOGUES)
    chunks = collect_chunks(SOURCES_DIR, CATALOGUES)
    KnowledgeBase.build(chunks, SentenceTransformerEmbedder()).save(INDEX_DIR, sources_sha256(paths))
    print(f"{len(chunks)} chunks from {len(paths)} files -> {INDEX_DIR.relative_to(AI)}")


if __name__ == "__main__":
    main()
