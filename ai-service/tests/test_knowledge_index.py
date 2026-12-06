import json

import numpy as np
import pytest

from ai_service.knowledge.chunking import Chunk
from ai_service.knowledge.index import KnowledgeBase, KnowledgeIndexError
from fakes import HashingEmbedder


def chunk(reference: str, text: str) -> Chunk:
    return Chunk(id=f"test#{reference}", reference=reference, text=text)


def sample_kb() -> KnowledgeBase:
    return KnowledgeBase.build(
        [chunk("A", "gestão de riscos"), chunk("B", "notificação de incidentes")], HashingEmbedder()
    )


def test_search_returns_most_similar_first():
    hits = sample_kb().search("incidentes notificação", k=2, min_score=0.0)
    assert hits[0].reference == "B"
    assert hits[0].text == "notificação de incidentes"
    assert hits[0].score > hits[1].score


def test_search_respects_k():
    assert len(sample_kb().search("riscos", k=1, min_score=0.0)) == 1


def test_search_drops_hits_below_min_score():
    assert sample_kb().search("incidentes notificação", k=2, min_score=0.99) == []


def test_search_on_empty_index_returns_nothing():
    assert KnowledgeBase.build([], HashingEmbedder()).search("riscos", k=3, min_score=0.0) == []


def test_references():
    assert sample_kb().references == {"A", "B"}


def test_excerpts_give_the_first_chunk_of_each_reference_asked_for_in_order():
    kb = KnowledgeBase.build(
        [chunk("A", "gestão de riscos"), Chunk(id="a#1", reference="A", text="mais riscos"), chunk("B", "incidentes")],
        HashingEmbedder(),
    )

    hits = kb.excerpts(["B", "desconhecida", "A", "B"])

    assert [(h.reference, h.text) for h in hits] == [("B", "incidentes"), ("A", "gestão de riscos")]


def test_save_and_load_roundtrip(tmp_path):
    kb = sample_kb()
    kb.save(tmp_path, sources_sha256="abc")
    loaded = KnowledgeBase.load(tmp_path, HashingEmbedder())
    assert loaded.search("riscos", k=2, min_score=0.0) == kb.search("riscos", k=2, min_score=0.0)
    manifest = json.loads((tmp_path / "manifest.json").read_text())
    assert manifest == {
        "model": "fake-hashing",
        "dim": 256,
        "count": 2,
        "sources_sha256": "abc",
        "max_tokens": 128,
        "max_chunk_tokens": 5,  # "notificação de incidentes": 3 words + 2 special tokens
    }


def test_load_rejects_other_model(tmp_path):
    sample_kb().save(tmp_path, sources_sha256="abc")
    other = HashingEmbedder()
    other.model_name = "another-model"
    with pytest.raises(KnowledgeIndexError, match="another-model"):
        KnowledgeBase.load(tmp_path, other)


def test_load_rejects_missing_directory(tmp_path):
    with pytest.raises(KnowledgeIndexError, match="missing"):
        KnowledgeBase.load(tmp_path / "nope", HashingEmbedder())


def test_load_rejects_count_mismatch(tmp_path):
    sample_kb().save(tmp_path, sources_sha256="abc")
    np.save(tmp_path / "embeddings.npy", np.zeros((1, 256), dtype=np.float32))
    with pytest.raises(KnowledgeIndexError, match="inconsistent"):
        KnowledgeBase.load(tmp_path, HashingEmbedder())


def test_fake_embedder_gives_unit_vectors():
    vectors = HashingEmbedder().embed(["gestão de riscos", ""])
    assert vectors.dtype == np.float32
    assert np.isclose(np.linalg.norm(vectors[0]), 1.0)
    assert not vectors[1].any()  # no words: zero vector, never NaN


def test_search_keeps_the_best_chunk_of_each_reference():
    kb = KnowledgeBase.build(
        [
            chunk("A", "notificação de incidentes ao CNCS"),
            Chunk(id="test#A2", reference="A", text="notificação de incidentes em 24 horas"),
            chunk("B", "incidentes significativos"),
        ],
        HashingEmbedder(),
    )
    hits = kb.search("notificação de incidentes", k=2, min_score=0.0)
    assert [h.reference for h in hits] == ["A", "B"]  # the second chunk of A does not take B's place


def test_search_many_gives_each_query_a_place_before_any_gets_two():
    kb = KnowledgeBase.build(
        [
            chunk("A1", "cópias de segurança diárias"),
            chunk("A2", "cópias de segurança testadas"),
            chunk("A3", "cópias de segurança cifradas"),
            chunk("B1", "autenticação multifator"),
        ],
        HashingEmbedder(),
    )
    hits = kb.search_many(["cópias de segurança", "autenticação multifator"], k=2, min_score=0.1)
    assert {h.reference for h in hits} == {"B1", hits[0].reference}
    assert hits[0].reference.startswith("A") and hits[1].reference == "B1"


def test_search_many_does_not_repeat_a_reference_found_by_two_queries():
    hits = sample_kb().search_many(["notificação de incidentes", "incidentes"], k=5, min_score=0.5)
    assert [h.reference for h in hits] == ["B"]


def test_search_many_embeds_all_queries_in_one_batch():
    embedder = HashingEmbedder()
    kb = KnowledgeBase.build([chunk("A", "riscos")], embedder)
    kb.search_many(["um", "dois", "três"], k=3, min_score=0.0)
    assert embedder.calls[-1] == ["um", "dois", "três"]


def test_search_many_without_queries_returns_nothing():
    assert sample_kb().search_many([], k=3, min_score=0.0) == []
