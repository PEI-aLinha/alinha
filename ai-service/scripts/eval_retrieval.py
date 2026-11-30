"""Measure whether the knowledge base finds the right legislation, with the real embedding model.

Run from ai-service/ after regenerating the index:

    uv run python scripts/eval_retrieval.py

Two sets, both searched for the top-k excerpts with min_score 0, so only the ranking is measured:

- eval/questions.yaml: short questions. A question passes when any of its expected sources is among its results.
- eval/contexts.yaml: real-shaped draft contexts, searched the way the service does (drafts.build_queries, one query
  per gap, merged, drafts.excerpt_budget excerpts). A gap passes when any of its expected sources is among its context's results.

Prints each miss and the recall@k of each set, and exits with code 1 when either is below MIN_RECALL.
"""

from __future__ import annotations

import sys
from pathlib import Path
from typing import Any

import yaml

from ai_service.config import Settings
from ai_service.drafts import build_queries, excerpt_budget
from ai_service.knowledge.embedder import Embedder, SentenceTransformerEmbedder
from ai_service.knowledge.index import KnowledgeBase

AI = Path(__file__).resolve().parents[1]
QUESTIONS = AI / "eval" / "questions.yaml"
CONTEXTS = AI / "eval" / "contexts.yaml"
MIN_RECALL = 0.8

# The service defaults, read without building Settings (which needs LLM_PROVIDER and BAO_TOKEN).
DEFAULT_TOP_K: int = Settings.model_fields["knowledge_top_k"].default
DEFAULT_INDEX_DIR: Path = Settings.model_fields["knowledge_dir"].default


def load_questions(path: Path = QUESTIONS) -> list[dict[str, Any]]:
    return yaml.safe_load(path.read_text(encoding="utf-8"))


def load_contexts(path: Path = CONTEXTS) -> list[dict[str, Any]]:
    return yaml.safe_load(path.read_text(encoding="utf-8"))


def evaluate(kb: KnowledgeBase, questions: list[dict[str, Any]], k: int) -> tuple[float, list[str]]:
    """recall@k and a line per missed question."""
    misses: list[str] = []
    for q in questions:
        found = [h.reference for h in kb.search(q["question"], k=k, min_score=0.0)]
        if not set(q["expected_sources"]) & set(found):
            misses.append(f"MISS {q['question']}\n     expected one of {q['expected_sources']}\n     got {found}")
    return (len(questions) - len(misses)) / len(questions), misses


def evaluate_contexts(kb: KnowledgeBase, contexts: list[dict[str, Any]], k: int) -> tuple[float, list[str]]:
    """recall@k over every gap of every context, and a line per missed gap."""
    misses: list[str] = []
    gaps = 0
    for c in contexts:
        queries = build_queries(c["context"])
        found = [h.reference for h in kb.search_many(queries, k=excerpt_budget(len(queries), k), min_score=0.0)]
        for gap, expected in c["expected"].items():
            gaps += 1
            if not set(expected) & set(found):
                misses.append(f"MISS {c['name']} / {gap}\n     expected one of {expected}\n     got {found}")
    return (gaps - len(misses)) / gaps, misses


def main(
    embedder: Embedder | None = None,
    index_dir: Path = DEFAULT_INDEX_DIR,
    k: int = DEFAULT_TOP_K,
    questions_path: Path = QUESTIONS,
    contexts_path: Path = CONTEXTS,
) -> int:
    kb = KnowledgeBase.load(index_dir, embedder or SentenceTransformerEmbedder())
    passed = True
    for name, (recall, misses) in (
        ("questions", evaluate(kb, load_questions(questions_path), k)),
        ("contexts", evaluate_contexts(kb, load_contexts(contexts_path), k)),
    ):
        for miss in misses:
            print(miss)
        print(f"{name}: recall@{k} = {recall:.2f}, minimum {MIN_RECALL:.2f}")
        passed = passed and recall >= MIN_RECALL
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
