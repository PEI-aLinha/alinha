"""Read-only knowledge index: chunks of reference legislation and their vectors, stored as files.

The index is generated offline by ``scripts/ingest.py`` and committed. At runtime the service only loads and
searches it (RNF11: the AI Service writes no platform data). Files in the index directory:

- ``chunks.jsonl``: one ``{"id", "reference", "text"}`` per line, in the same order as the vectors
- ``embeddings.npy``: float32 matrix ``(count, dim)`` with unit-norm rows
- ``manifest.json``: ``{"model", "dim", "count", "sources_sha256"}``
"""

from __future__ import annotations

import json
from dataclasses import asdict, dataclass
from pathlib import Path

import numpy as np

from ai_service.knowledge.chunking import Chunk
from ai_service.knowledge.embedder import Embedder

CHUNKS_FILE = "chunks.jsonl"
EMBEDDINGS_FILE = "embeddings.npy"
MANIFEST_FILE = "manifest.json"


class KnowledgeIndexError(Exception):
    """The index is missing, incomplete, or was built with another model."""


@dataclass(frozen=True)
class Hit:
    reference: str
    text: str
    score: float


class KnowledgeBase:
    def __init__(self, chunks: list[Chunk], vectors: np.ndarray, embedder: Embedder) -> None:
        self._chunks = chunks
        self._vectors = vectors
        self._embedder = embedder

    @classmethod
    def build(cls, chunks: list[Chunk], embedder: Embedder) -> KnowledgeBase:
        vectors = embedder.embed([c.text for c in chunks])
        return cls(chunks, np.asarray(vectors, dtype=np.float32), embedder)

    def save(self, directory: Path, sources_sha256: str) -> None:
        directory.mkdir(parents=True, exist_ok=True)
        with (directory / CHUNKS_FILE).open("w", encoding="utf-8") as f:
            for chunk in self._chunks:
                f.write(json.dumps(asdict(chunk), ensure_ascii=False) + "\n")
        np.save(directory / EMBEDDINGS_FILE, self._vectors)
        manifest = {
            "model": self._embedder.model_name,
            "dim": int(self._vectors.shape[1]),
            "count": len(self._chunks),
            "sources_sha256": sources_sha256,
        }
        (directory / MANIFEST_FILE).write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")

    @classmethod
    def load(cls, directory: Path, embedder: Embedder) -> KnowledgeBase:
        paths = [directory / name for name in (CHUNKS_FILE, EMBEDDINGS_FILE, MANIFEST_FILE)]
        missing = [p.name for p in paths if not p.is_file()]
        if missing:
            raise KnowledgeIndexError(f"knowledge index in {directory} is missing {', '.join(missing)}")

        manifest = json.loads((directory / MANIFEST_FILE).read_text(encoding="utf-8"))
        if manifest.get("model") != embedder.model_name:
            raise KnowledgeIndexError(
                f"knowledge index was built with {manifest.get('model')!r}, "
                f"but the service uses {embedder.model_name!r}: run scripts/ingest.py"
            )
        with (directory / CHUNKS_FILE).open(encoding="utf-8") as f:
            chunks = [Chunk(**json.loads(line)) for line in f if line.strip()]
        # allow_pickle=False: the file holds only numbers, never objects.
        vectors = np.load(directory / EMBEDDINGS_FILE, allow_pickle=False)
        expected_shape = (manifest.get("count"), manifest.get("dim"))
        if vectors.ndim != 2 or vectors.shape != expected_shape or len(chunks) != len(vectors):
            raise KnowledgeIndexError(f"knowledge index in {directory} is inconsistent: run scripts/ingest.py")
        return cls(chunks, vectors.astype(np.float32, copy=False), embedder)

    def search(self, query: str, k: int, min_score: float) -> list[Hit]:
        """Up to k hits with distinct references, best first.

        A long article is split into several chunks with the same reference. Only the best chunk of each reference
        is kept, so the k places go to k different sources instead of repeats of one article.
        """
        if not self._chunks or k <= 0:
            return []
        scores = self._vectors @ self._embedder.embed([query])[0]
        hits: list[Hit] = []
        seen: set[str] = set()
        for i in np.argsort(-scores, kind="stable"):
            if scores[i] < min_score:
                break  # sorted: every later score is lower
            chunk = self._chunks[i]
            if chunk.reference in seen:
                continue
            seen.add(chunk.reference)
            hits.append(Hit(reference=chunk.reference, text=chunk.text, score=float(scores[i])))
            if len(hits) == k:
                break
        return hits

    @property
    def references(self) -> set[str]:
        return {c.reference for c in self._chunks}
