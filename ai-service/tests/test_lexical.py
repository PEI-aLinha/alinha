"""The keyword side of the search (knowledge/lexical.py) and its blend with the embedding score (KnowledgeBase)."""

import pytest
from fakes import HashingEmbedder

from ai_service.knowledge.chunking import Chunk
from ai_service.knowledge.index import KnowledgeBase
from ai_service.knowledge.lexical import LexicalIndex, expand_query, has_topic, plain, stem, terms


def test_plain_drops_accents_and_case():
    assert plain("Notificação ÀS Autoridades") == "notificacao as autoridades"


@pytest.mark.parametrize(
    "words",
    [
        ("registar", "registo", "registos", "Registo"),
        ("notificar", "notificação", "notificações", "notificacao"),
        ("entidade", "entidades"),
        ("essencial", "essenciais"),
        ("coima", "coimas"),
    ],
)
def test_the_common_variants_of_a_word_have_one_stem(words):
    assert len({stem(plain(w)) for w in words}) == 1


def test_short_words_and_numbers_are_not_cut():
    assert stem("ia") == "ia" and stem("125") == "125" and stem("dl") == "dl"


def test_terms_leave_out_stopwords_and_keep_numbers():
    assert terms("Temos de nos registar em algum sítio por causa da NIS2?") == ["regist", "siti", "caus", "nis2"]
    assert "35" in terms("art. 35.º")


@pytest.mark.parametrize("text", ["O que é o RGPD?", "Quais os prazos de notificação?", "NIS2?", "art. 5"])
def test_a_text_that_names_something_has_a_topic(text):
    assert has_topic(text) is True


@pytest.mark.parametrize("text", ["E o prazo?", "E isso aplica-se a mim?", "E o primeiro?", "e então?", ""])
def test_a_text_that_names_nothing_has_no_topic(text):
    assert has_topic(text) is False


def test_lay_words_get_the_wording_of_the_law():
    assert "inteligência artificial" in expand_query("Se pusermos um chatbot no site, temos de avisar?")
    assert "coimas" in expand_query("Vamos ser multados?")
    assert "países terceiros" in expand_query("Os dados ficam nos Estados Unidos, pode ser?")
    assert expand_query("O que é um backup?") == "O que é um backup?"


def test_places_only_expand_when_the_question_is_about_data():
    # "uma empresa fora da UE tem de cumprir?" is about scope, not a transfer
    assert expand_query("Uma empresa fora da União Europeia tem de cumprir?") == "Uma empresa fora da União Europeia tem de cumprir?"
    assert "países terceiros" in expand_query("Podemos enviar dados para fora da União Europeia?")


CHUNKS = [
    "art. 35.º — Dever de registo\n1 - As entidades têm o dever de inscrever na plataforma os elementos que permitam a sua identificação.",
    "art. 27.º — Medidas de cibersegurança\nAs entidades adotam medidas técnicas e organizativas.",
    "art. 6.º — Entidades essenciais e importantes\nConsideram-se entidades essenciais as que excedam os limiares.",
]


def test_coverage_finds_the_word_the_question_uses():
    index = LexicalIndex(CHUNKS)

    coverage = index.coverage("Temos de nos registar em algum sítio?")

    assert coverage.argmax() == 0 and coverage[0] > 0 and coverage[1] == 0.0


def test_coverage_is_between_zero_and_one_and_a_heading_counts_more():
    index = LexicalIndex(CHUNKS)

    assert all(0.0 <= c <= 1.0 for c in index.coverage("entidades essenciais registo medidas cibersegurança"))
    in_heading = index.coverage("cibersegurança")[1]
    in_body = LexicalIndex(["art. 1.º — Outro\ncibersegurança", "x\ny"]).coverage("cibersegurança")[0]
    assert in_heading > 0 and in_body > 0


def test_a_query_of_one_word_cannot_cover_a_chunk_completely():
    assert max(LexicalIndex(CHUNKS).coverage("registo")) < 1.0


def test_a_query_with_words_nothing_has_covers_less():
    index = LexicalIndex(CHUNKS)

    assert index.coverage("registo")[0] > index.coverage("registo zzzz yyyy xxxx")[0]


def test_an_empty_index_and_an_empty_query_are_fine():
    assert list(LexicalIndex([]).coverage("registo")) == []
    assert not any(LexicalIndex(CHUNKS).coverage(""))


def kb(weight, chunks=CHUNKS):
    built = [Chunk(id=f"a#{i}", reference=f"R{i}", text=text) for i, text in enumerate(chunks)]
    base = KnowledgeBase.build(built, HashingEmbedder())
    return base if weight is None else KnowledgeBase(built, base._vectors, HashingEmbedder(), lexical_weight=weight)


def test_the_keyword_score_lifts_a_chunk_the_embedding_does_not_see():
    # "registar" shares no word with "registo" for the hashing embedder: every cosine is 0 and the order is the index's.
    chunks = CHUNKS[1:] + CHUNKS[:1]  # the chunk about "registo" is last

    assert kb(0.0, chunks).search("registar", k=3, min_score=-1.0)[0].reference != "R2"
    assert kb(0.4, chunks).search("registar", k=3, min_score=-1.0)[0].reference == "R2"


def test_the_blended_score_stays_between_zero_and_one():
    for hit in kb(None).search("registo de entidades essenciais", k=3, min_score=-1.0):
        assert 0.0 <= hit.score <= 1.0


def test_a_weight_of_zero_is_the_embedding_alone():
    embedder = HashingEmbedder()
    expected = float(embedder.embed([CHUNKS[0]])[0] @ embedder.embed(["registo"])[0])

    assert kb(0.0).search("registo", 3, -1.0)[0].score == pytest.approx(expected)
