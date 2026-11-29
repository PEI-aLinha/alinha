"""Turn texts into vectors for the knowledge base.

The model runs locally, inside the service: no text is sent to an outside service. The revision is pinned to a
Hugging Face commit so the vectors in the generated index always match the model the service loads.
"""

from __future__ import annotations

from typing import Protocol

import numpy as np

EMBEDDING_MODEL = "sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2"
EMBEDDING_REVISION = "e8f8c211226b894fcb81acc59f3b34ba3efd5f42"


class Embedder(Protocol):
    """Returns float32 vectors of shape (len(texts), dim) with unit norm, so a dot product is the cosine."""

    model_name: str

    def embed(self, texts: list[str]) -> np.ndarray: ...


class SentenceTransformerEmbedder:
    # The revision is part of the name, so an index built with another revision of the model is rejected too.
    model_name = f"{EMBEDDING_MODEL}@{EMBEDDING_REVISION}"

    def __init__(self) -> None:
        # Imported here, not at module level, so the tests (which use a fake embedder) never load torch.
        from sentence_transformers import SentenceTransformer

        self._model = SentenceTransformer(EMBEDDING_MODEL, revision=EMBEDDING_REVISION, device="cpu")

    def embed(self, texts: list[str]) -> np.ndarray:  # pragma: no cover - needs the real model
        vectors = self._model.encode(texts, normalize_embeddings=True, convert_to_numpy=True)
        return np.asarray(vectors, dtype=np.float32)
