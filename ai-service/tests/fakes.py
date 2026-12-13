"""Test doubles shared by several test files."""

import hashlib
import json
import re
from pathlib import Path

import numpy as np
import yaml
from jsonschema import Draft202012Validator, FormatChecker

from ai_service.knowledge.chunking import Chunk

_WORD = re.compile(r"\w+")
CONTRACT = Path(__file__).resolve().parents[2] / "contracts" / "ai" / "ai-service.v1.yaml"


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


def contract_validator(schema: str):
    """Validator for one `components.schemas` entry of contracts/ai, with its `$ref`s to the others resolved."""
    components = yaml.safe_load(CONTRACT.read_text(encoding="utf-8"))["components"]
    root = {"components": components, "$ref": f"#/components/schemas/{schema}"}
    return Draft202012Validator(root, format_checker=FormatChecker())


RISK_SCENARIO_ANSWER = {
    "scenario": "Um ataque de ransomware cifra o servidor de ficheiros e a empresa fica sem os documentos durante vários dias.",
    "impactMinEur": 8000,
    "impactMaxEur": 40000,
    "mitigation": "Guardar uma cópia fora do servidor e testar a recuperação todos os trimestres.",
    "mitigationCostEur": 1800,
}


def items_answer(context: dict) -> str:
    """A well-formed structured answer for context.actions: every action once, ranked in the order sent."""
    if isinstance(context.get("untrusted"), dict) and "risk" in context["untrusted"]:
        return json.dumps(RISK_SCENARIO_ANSWER)
    return json.dumps({"items": [
        {"actionId": a["id"], "rank": n, "rationale": f"Texto da ação {n}."}
        for n, a in enumerate(context.get("actions", []), start=1)
    ]})
