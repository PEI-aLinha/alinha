"""Build the knowledge index from the reference texts and the control catalogues.

Run from ai-service/ after changing a file in knowledge/sources/ or a catalogue:

    uv run python scripts/ingest.py

It writes knowledge/index/ (chunks.jsonl, embeddings.npy, manifest.json), which is committed. The manifest keeps a
hash of the sources, and tests/test_ingest.py fails while the index is older than them.
"""

from __future__ import annotations

import hashlib
from pathlib import Path

from ai_service.knowledge.chunking import Chunk, ChunkLimit, chunk_catalogue, chunk_markdown
from ai_service.knowledge.embedder import Embedder, SentenceTransformerEmbedder
from ai_service.knowledge.index import KnowledgeBase

AI = Path(__file__).resolve().parents[1]
REPO = AI.parent
SOURCES_DIR = AI / "knowledge" / "sources"
INDEX_DIR = AI / "knowledge" / "index"
FRAMEWORKS_DIR = REPO / "frameworks"
# Catalogue folders relative to FRAMEWORKS_DIR; each holds a catalogue.yaml. The folder is the chunk id prefix, so
# two versions of a framework never collide.
CATALOGUES = ["nis2-qnrcs/v1"]
CATALOGUE_FILE = "catalogue.yaml"


def catalogue_paths(frameworks_dir: Path, catalogues: list[str]) -> list[Path]:
    return [frameworks_dir / name / CATALOGUE_FILE for name in catalogues]


def source_files(sources_dir: Path, frameworks_dir: Path, catalogues: list[str]) -> list[Path]:
    return sorted(sources_dir.glob("*.md")) + catalogue_paths(frameworks_dir, catalogues)


def sources_sha256(paths: list[Path]) -> str:
    """Hash of every source file (name and bytes), in path order, so the result does not depend on the caller."""
    digest = hashlib.sha256()
    for path in sorted(paths):
        digest.update(path.name.encode() + b"\0")
        digest.update(path.read_bytes())
        digest.update(b"\0")
    return digest.hexdigest()


def collect_chunks(sources_dir: Path, frameworks_dir: Path, catalogues: list[str], limit: ChunkLimit) -> list[Chunk]:
    chunks: list[Chunk] = []
    for path in sorted(sources_dir.glob("*.md")):
        chunks.extend(chunk_markdown(path, limit))
    for name, path in zip(catalogues, catalogue_paths(frameworks_dir, catalogues), strict=True):
        chunks.extend(chunk_catalogue(path, name, limit))
    ids = [c.id for c in chunks]
    duplicates = sorted({i for i in ids if ids.count(i) > 1})
    if duplicates:
        raise ValueError(f"duplicate chunk ids (two sources with the same name?): {', '.join(duplicates)}")
    return chunks


def model_limit(embedder: Embedder) -> ChunkLimit:
    """Chunks measured in the model's own tokens, so none is longer than what the model reads."""
    return ChunkLimit(max_len=embedder.max_tokens, length=embedder.count_tokens)


def main(
    embedder: Embedder | None = None,
    sources_dir: Path = SOURCES_DIR,
    frameworks_dir: Path = FRAMEWORKS_DIR,
    catalogues: list[str] = CATALOGUES,
    index_dir: Path = INDEX_DIR,
) -> None:
    embedder = embedder or SentenceTransformerEmbedder()
    paths = source_files(sources_dir, frameworks_dir, catalogues)
    chunks = collect_chunks(sources_dir, frameworks_dir, catalogues, model_limit(embedder))
    KnowledgeBase.build(chunks, embedder).save(index_dir, sources_sha256(paths))
    print(f"{len(chunks)} chunks from {len(paths)} files -> {index_dir}")


if __name__ == "__main__":
    main()
