import json
from pathlib import Path

import eval_retrieval
from eval_retrieval import evaluate, evaluate_contexts, load_contexts, load_questions
from fakes import HashingEmbedder

from ai_service.knowledge.chunking import Chunk
from ai_service.knowledge.index import KnowledgeBase

AI = Path(__file__).resolve().parents[1]


def index_references() -> set[str]:
    with (AI / "knowledge/index/chunks.jsonl").open(encoding="utf-8") as f:
        return {json.loads(line)["reference"] for line in f}


def test_eval_set_is_valid():
    questions = load_questions()
    assert 10 <= len(questions) <= 100
    refs = index_references()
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


def test_eval_contexts_are_valid():
    contexts = load_contexts()
    assert contexts
    refs = index_references()
    for c in contexts:
        gap_ids = [g["controlId"] for g in c["context"]["gaps"]]
        assert sorted(c["expected"]) == sorted(gap_ids), c["name"]  # every gap is evaluated, and only gaps
        for expected in c["expected"].values():
            assert expected and set(expected) <= refs, c["name"]


def test_evaluate_contexts_counts_each_gap():
    kb = KnowledgeBase.build(
        [Chunk("a#0", "A", "cópias de segurança"), Chunk("a#1", "B", "autenticação multifator")], HashingEmbedder()
    )
    contexts = [{
        "name": "c",
        "context": {"gaps": [{"controlId": "X", "title": "cópias de segurança"}]},
        "expected": {"X": ["A"], "Y": ["C"]},  # C is not in the index: a miss
    }]
    recall, misses = evaluate_contexts(kb, contexts, k=1)
    assert recall == 0.5
    assert len(misses) == 1 and "c / Y" in misses[0]


def write_eval_files(tmp_path, expected_question_source: str):
    questions = tmp_path / "questions.yaml"
    questions.write_text(
        f'- question: "cópias de segurança"\n  expected_sources: ["{expected_question_source}"]\n', encoding="utf-8"
    )
    contexts = tmp_path / "contexts.yaml"
    contexts.write_text(
        '- name: "c"\n  context:\n    gaps:\n      - title: "autenticação multifator"\n'
        '  expected:\n    X: ["B"]\n',
        encoding="utf-8",
    )
    return questions, contexts


def eval_index(tmp_path):
    embedder = HashingEmbedder()
    kb = KnowledgeBase.build(
        [Chunk("a#0", "A", "cópias de segurança"), Chunk("a#1", "B", "autenticação multifator")], embedder
    )
    kb.save(tmp_path / "index", sources_sha256="test")
    return embedder, tmp_path / "index"


def test_main_passes_when_both_sets_reach_the_minimum(tmp_path, capsys):
    embedder, index = eval_index(tmp_path)
    questions, contexts = write_eval_files(tmp_path, "A")

    code = eval_retrieval.main(embedder, index, k=1, questions_path=questions, contexts_path=contexts)

    assert code == 0
    out = capsys.readouterr().out
    assert "questions: recall@1 = 1.00" in out and "contexts: recall@1 = 1.00" in out


def test_main_fails_and_prints_misses_below_the_minimum(tmp_path, capsys):
    embedder, index = eval_index(tmp_path)
    questions, contexts = write_eval_files(tmp_path, "B")  # the question finds A first

    code = eval_retrieval.main(embedder, index, k=1, questions_path=questions, contexts_path=contexts)

    assert code == 1
    out = capsys.readouterr().out
    assert "MISS cópias de segurança" in out and "questions: recall@1 = 0.00" in out
