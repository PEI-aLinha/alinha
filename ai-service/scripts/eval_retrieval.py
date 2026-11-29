"""Measure whether the knowledge base finds the right legislation, with the real embedding model.

Run from ai-service/ after regenerating the index:

    uv run python scripts/eval_retrieval.py

For each question in eval/questions.yaml it searches the top-k excerpts (min_score 0, so only the ranking is
measured). A question passes when any of its expected sources is among them. Prints each miss and recall@k, and
exits with code 1 when recall@k is below MIN_RECALL.
"""

from __future__ import annotations

import sys
from pathlib import Path
from typing import Any

import yaml

from ai_service.config import Settings
from ai_service.knowledge.embedder import Embedder, SentenceTransformerEmbedder
from ai_service.knowledge.index import KnowledgeBase

AI = Path(__file__).resolve().parents[1]
QUESTIONS = AI / "eval" / "questions.yaml"
MIN_RECALL = 0.8

# The service defaults, read without building Settings (which needs LLM_PROVIDER and BAO_TOKEN).
DEFAULT_TOP_K: int = Settings.model_fields["knowledge_top_k"].default
DEFAULT_INDEX_DIR: Path = Settings.model_fields["knowledge_dir"].default


def load_questions(path: Path = QUESTIONS) -> list[dict[str, Any]]:
    return yaml.safe_load(path.read_text(encoding="utf-8"))


def evaluate(kb: KnowledgeBase, questions: list[dict[str, Any]], k: int) -> tuple[float, list[str]]:
    """recall@k and a line per missed question."""
    misses: list[str] = []
    for q in questions:
        found = [h.reference for h in kb.search(q["question"], k=k, min_score=0.0)]
        if not set(q["expected_sources"]) & set(found):
            misses.append(f"MISS {q['question']}\n     expected one of {q['expected_sources']}\n     got {found}")
    return (len(questions) - len(misses)) / len(questions), misses


def main(embedder: Embedder | None = None, index_dir: Path = DEFAULT_INDEX_DIR, k: int = DEFAULT_TOP_K) -> int:
    kb = KnowledgeBase.load(index_dir, embedder or SentenceTransformerEmbedder())
    questions = load_questions()
    recall, misses = evaluate(kb, questions, k)
    for miss in misses:
        print(miss)
    print(f"recall@{k} = {recall:.2f} ({len(questions) - len(misses)}/{len(questions)}), minimum {MIN_RECALL:.2f}")
    return 0 if recall >= MIN_RECALL else 1


if __name__ == "__main__":
    sys.exit(main())
