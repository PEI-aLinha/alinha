"""Test doubles shared by several test files."""

import hashlib
import re

import numpy as np

from ai_service.knowledge.chunking import Chunk

_WORD = re.compile(r"\w+")


class HashingEmbedder:
    """Bag-of-words embedder: each lower-case word adds 1 to a hashed position, then the vector is normalised.

    Texts that share words get similar vectors, which is enough to test search without the real model.
    """

    model_name = "fake-hashing"

    def __init__(self, dim: int = 256, max_tokens: int = 128) -> None:
        self.dim = dim
        self.max_tokens = max_tokens
        self.calls: list[list[str]] = []

    def count_tokens(self, text: str) -> int:
        return len(_WORD.findall(text)) + 2  # one token per word, plus the two special tokens of a real model

    def embed(self, texts: list[str]) -> np.ndarray:
        self.calls.append(list(texts))
        vectors = np.zeros((len(texts), self.dim), dtype=np.float32)
        for row, text in enumerate(texts):
            for word in _WORD.findall(text.lower()):
                bucket = int.from_bytes(hashlib.sha256(word.encode()).digest()[:4], "big") % self.dim
                vectors[row, bucket] += 1.0
        norms = np.linalg.norm(vectors, axis=1, keepdims=True)
        return vectors / np.where(norms == 0, 1.0, norms)


# A tiny stand-in for the legislation index: every app the tests build searches this, unless a test passes its own.
TEST_LEGISLATION = [
    Chunk(id="rjc#0", reference="Decreto-Lei n.º 125/2025, artigo 27.º",
          text="Medidas técnicas e organizativas para gerir riscos."),
    Chunk(id="rjc#1", reference="Decreto-Lei n.º 125/2025, artigo 42.º",
          text="Notificação de incidentes significativos ao CNCS."),
]
