import json
from pathlib import Path

from eval_retrieval import evaluate, load_questions
from fakes import HashingEmbedder

from ai_service.knowledge.chunking import Chunk
from ai_service.knowledge.index import KnowledgeBase

AI = Path(__file__).resolve().parents[1]


def test_eval_set_is_valid():
    questions = load_questions()
    assert 10 <= len(questions) <= 20
    with (AI / "knowledge/index/chunks.jsonl").open(encoding="utf-8") as f:
        refs = {json.loads(line)["reference"] for line in f}
    for q in questions:
        assert q["question"] and q["expected_sources"]
        assert set(q["expected_sources"]) <= refs, q["question"]


def test_eval_questions_are_unique():
    questions = [q["question"] for q in load_questions()]
    assert len(questions) == len(set(questions))


def test_evaluate_counts_hits_and_misses():
    kb = KnowledgeBase.build(
        [Chunk("a#0", "A", "cópias de segurança"), Chunk("a#1", "B", "autenticação multifator")], HashingEmbedder()
    )
    questions = [
        {"question": "cópias de segurança", "expected_sources": ["A"]},
        {"question": "autenticação multifator", "expected_sources": ["A"]},  # B is first, k=1: a miss
    ]
    recall, misses = evaluate(kb, questions, k=1)
    assert recall == 0.5
    assert len(misses) == 1 and "autenticação multifator" in misses[0]
