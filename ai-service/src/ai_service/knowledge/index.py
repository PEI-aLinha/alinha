"""Read-only knowledge index: chunks of reference legislation and their vectors, stored as files.

The index is generated offline by ``scripts/ingest.py`` and committed. At runtime the service only loads and
searches it (RNF11: the AI Service writes no platform data). Files in the index directory:

- ``chunks.jsonl``: one ``{"id", "reference", "text"}`` per line, in the same order as the vectors
- ``embeddings.npy``: float32 matrix ``(count, dim)`` with unit-norm rows
- ``manifest.json``: ``{"model", "dim", "count", "sources_sha256", "max_tokens", "max_chunk_tokens"}``: the model's
  input limit and the longest chunk, in tokens, so a test can check that every chunk is embedded whole
"""

from __future__ import annotations

import json
import re
from dataclasses import asdict, dataclass
from pathlib import Path

import numpy as np

from ai_service.knowledge.chunking import Chunk
from ai_service.knowledge.embedder import Embedder
from ai_service.knowledge.lexical import LexicalIndex, expand_query

CHUNKS_FILE = "chunks.jsonl"
EMBEDDINGS_FILE = "embeddings.npy"
MANIFEST_FILE = "manifest.json"

# How much of a hit's score is the keyword coverage (knowledge/lexical.py); the rest is the embedding's cosine. Measured over
# eval/questions.yaml (README, "Thresholds"): 0 is the embedding alone, and recall@8 is flat from 0.4 to 0.5.
LEXICAL_WEIGHT = 0.4

# The longest text of one article sent to the LLM when a hit is expanded to its whole article (see expand).
MAX_ARTICLE_CHARS = 2500


# A reference that ends at an article: "DL 125/2025, art. 27.º" or "Decreto-Lei n.º 125/2025, artigo 27.º".
_ARTICLE_END = re.compile(r"(?:art\.|artigo)\s*(\d{1,3})\.?º?$", re.IGNORECASE)


class KnowledgeIndexError(Exception):
    """The index is missing, incomplete, or was built with another model."""


@dataclass(frozen=True)
class Hit:
    reference: str
    text: str
    score: float


class KnowledgeBase:
    def __init__(
        self, chunks: list[Chunk], vectors: np.ndarray, embedder: Embedder, lexical_weight: float = LEXICAL_WEIGHT
    ) -> None:
        self._chunks = chunks
        self._vectors = vectors
        self._embedder = embedder
        self._lexical_weight = lexical_weight
        self._lexical = LexicalIndex(c.text for c in chunks) if lexical_weight > 0 else None
        self._by_reference: dict[str, list[int]] = {}
        for i, chunk in enumerate(chunks):
            self._by_reference.setdefault(chunk.reference, []).append(i)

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
            "max_tokens": self._embedder.max_tokens,
            "max_chunk_tokens": max((self._embedder.count_tokens(c.text) for c in self._chunks), default=0),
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
        return self.search_many([query], k, min_score)

    def search_many(self, queries: list[str], k: int, min_score: float) -> list[Hit]:
        """Up to k hits with distinct references for several queries (one per gap, say), embedded in one batch.

        The results are taken in turns: the best hit of each query, then the second best of each, and so on. So every
        query gets a place before any query gets two, and one gap with many close matches cannot take all k places.
        """
        if not self._chunks or not queries or k <= 0:
            return []
        scores = self._scores(queries)  # (chunks, queries)
        ranked = [self._ranked(scores[:, q], k, min_score) for q in range(len(queries))]
        hits: list[Hit] = []
        seen: set[str] = set()
        for rank in range(k):
            for query_hits in ranked:
                if rank < len(query_hits) and query_hits[rank].reference not in seen:
                    seen.add(query_hits[rank].reference)
                    hits.append(query_hits[rank])
                    if len(hits) == k:
                        return hits
        return hits

    def _scores(self, queries: list[str]) -> np.ndarray:
        """The score of every chunk for every query, (chunks, queries): the cosine blended with the keyword coverage.

        ``(1 - w) * cosine + w * coverage``, so a score stays between 0 and 1 and a chunk the embedding barely sees
        ("registar" against "dever de registo") can still be found by its words. The thresholds are on this score.
        """
        queries = [expand_query(q) for q in queries]
        cosine = self._vectors @ self._embedder.embed(queries).T
        if self._lexical is None:
            return cosine
        coverage = np.stack([self._lexical.coverage(q) for q in queries], axis=1)
        return (1 - self._lexical_weight) * cosine + self._lexical_weight * coverage

    def _ranked(self, scores: np.ndarray, k: int, min_score: float) -> list[Hit]:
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

    def excerpts(self, references: list[str]) -> list[Hit]:
        """The first chunk of each of ``references`` the index holds, in the order given, each reference once.

        For references the request names itself (an action's legal reference), not found by search: score 1.0.
        A reference the index does not hold is left out.
        """
        first: dict[str, Chunk] = {}
        for chunk in self._chunks:
            first.setdefault(chunk.reference, chunk)
        wanted = [first[r] for r in dict.fromkeys(references) if r in first]
        return [Hit(reference=c.reference, text=c.text, score=1.0) for c in wanted]

    def expand(self, hit: Hit, max_chars: int = MAX_ARTICLE_CHARS) -> Hit:
        """``hit`` with the text of every chunk of its reference, in index order, cut at ``max_chars``.

        Search finds the best chunk of an article, which can be the middle of a long one. The model answers better with the
        whole article. The reference and the score stay the ones of the hit, so citations and the retrieval signals are
        unaffected. A chunk repeats its article's heading and the last sentence of the one before it (chunking.py): the
        heading is dropped from the later chunks. Whole chunks only: the text stops before the one that would pass the cap
        (the first chunk is always kept).
        """
        indices = self._by_reference.get(hit.reference)
        if not indices or len(indices) == 1:
            return hit
        heading = self._chunks[indices[0]].text.split("\n", 1)[0]
        parts: list[str] = []
        total = 0
        for n, i in enumerate(indices):
            text = self._chunks[i].text
            if n and text.startswith(heading + "\n"):
                text = text[len(heading) + 1 :]
            if parts and total + len(text) + 1 > max_chars:
                break
            parts.append(text)
            total += len(text) + 1
        return Hit(reference=hit.reference, text="\n".join(parts), score=hit.score)

    def articles(self, numbers: list[str]) -> list[Hit]:
        """The first chunk of each reference that is exactly article N of a law ("... art. 27.º" or "..., artigo 27.º").

        For an article the question names itself ("artigo 27", "art. 27.º"): a direct lookup in every document, ahead of the
        semantic hits. Paragraph references ("art. 27.º, n.º 1") are not matched: they are found by search. Score 1.0, as in
        ``excerpts``. Each reference once, in index order.
        """
        wanted = {n.lstrip("0") for n in numbers if n}
        found: list[Hit] = []
        for reference, indices in self._by_reference.items():
            match = _ARTICLE_END.search(reference)
            if match and match.group(1) in wanted:
                chunk = self._chunks[indices[0]]
                found.append(Hit(reference=reference, text=chunk.text, score=1.0))
        return found

    @property
    def references(self) -> set[str]:
        return {c.reference for c in self._chunks}
