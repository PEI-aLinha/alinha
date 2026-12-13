"""The chat as an assistant (RF21 as amended): guidance, proposals of platform operations, handoff, retrieval of articles.

The model PROPOSES; the AI Service strips the tags, checks every proposal against context.assistant.actions and derives
the answer kind and the handoff reason from deterministic signals, never from the model's confidence.
"""

import re
import pytest
from fakes import HashingEmbedder
from fastapi.testclient import TestClient
from pydantic import SecretStr

from ai_service import prompts
from ai_service import drafts
from ai_service.assistant import (
    MAX_PROPOSED_ACTIONS,
    asks_for_a_person,
    handoff_reason,
    is_chitchat,
    is_courtesy,
    is_sensitive_topic,
    parse_answer,
    validate_proposals,
)
from ai_service.config import get_settings
from ai_service.knowledge.chunking import Chunk
from ai_service.knowledge.index import MAX_ARTICLE_CHARS, KnowledgeBase
from ai_service.main import create_app
from ai_service.providers.fake import FakeProvider

TOKEN = "test-service-token"
ARTICLE = "DL 125/2025, art. 27.º"
OTHER_LAW = "Regulamento 756/2026, art. 27.º"
QUESTION = "Que medidas técnicas e organizativas tenho de tomar para gerir riscos?"

CREATE_ASSET = {
    "id": "create-asset",
    "label": "Registar um ativo",
    "description": "Adds an asset to the inventory.",
    "params": [
        {"name": "name", "type": "string", "required": True, "maxLength": 20},
        {"name": "type", "type": "enum", "required": True, "values": ["server", "network", "other"]},
        {"name": "owner", "type": "string", "required": True, "maxLength": 120},
        {"name": "criticality", "type": "enum", "required": True, "values": ["low", "medium", "high"]},
        {"name": "description", "type": "string", "required": False, "maxLength": 50},
        {"name": "count", "type": "integer", "required": False, "minimum": 1, "maximum": 10},
    ],
}
INVITE = {
    "id": "invite-member",
    "label": "Convidar",
    "description": "Invites a colleague.",
    "params": [
        {"name": "email", "type": "string", "required": True, "personal": True},
        {"name": "role", "type": "enum", "required": True, "values": ["viewer", "editor"]},
    ],
}
OPEN_PAGE = {
    "id": "open-page",
    "label": "Abrir",
    "description": "Opens a page.",
    "params": [{"name": "page", "type": "enum", "required": True, "values": ["assets", "risks"]}],
}
CATALOGUE = {a["id"]: a for a in (CREATE_ASSET, INVITE, OPEN_PAGE)}
ASSET = '{"name":"Servidor","type":"server","owner":"TI","criticality":"high"}'


def knowledge(chunks=None):
    return KnowledgeBase.build(
        chunks or [Chunk(id="rjc#0", reference=ARTICLE, text="Medidas técnicas e organizativas para gerir riscos.")],
        HashingEmbedder(),
    )


def ask(provider, question=QUESTION, *, assistant=None, history=None, knowledge_base=None):
    app = create_app(provider=provider, service_token=SecretStr(TOKEN), knowledge=knowledge_base or knowledge())
    untrusted = {"question": [question]} | ({"history": history} if history else {})
    context = {"untrusted": untrusted} | ({"assistant": assistant} if assistant is not None else {})
    with TestClient(app) as c:
        r = c.post("/v1/drafts", json={"task": "question", "context": context}, headers={"Authorization": f"Bearer {TOKEN}"})
    assert r.status_code == 200, r.text
    return r.json()


def assistant_context(*actions, **extra):
    return {"actions": list(actions), "canHandoff": True, "page": {"route": "/org/acme/assets"}} | extra


# --- tags: tolerant parsing, stripped from the text ----------------------------------------------------------------------


def test_an_action_tag_is_stripped_and_its_json_read():
    parsed = parse_answer(f'Proponho o registo.\n<action id="create-asset">{ASSET}</action>')

    assert parsed.text == "Proponho o registo."
    assert parsed.proposals == [("create-asset", {"name": "Servidor", "type": "server", "owner": "TI", "criticality": "high"})]
    assert parsed.handoff_requested is False


@pytest.mark.parametrize(
    "tag",
    [
        pytest.param(f"<action id='create-asset'>{ASSET}</action>", id="single-quotes"),
        pytest.param(f'<action id="create-asset">{ASSET}', id="missing-closing-tag"),
        pytest.param(f'<action id=create-asset>{ASSET}</action>', id="unquoted-id"),
        pytest.param(f'<ACTION  id = "create-asset" >\n{ASSET}\n</ACTION>', id="case-and-spaces"),
        pytest.param(f'<action id="create-asset">{ASSET} </action >', id="spaced-closing-tag"),
    ],
)
def test_a_slightly_wrong_action_tag_is_still_understood(tag):
    parsed = parse_answer(f"Texto. {tag}")

    assert parsed.text == "Texto."
    assert [p[0] for p in parsed.proposals] == ["create-asset"]
    assert parsed.proposals[0][1]["name"] == "Servidor"


@pytest.mark.parametrize(
    "raw",
    [
        '<action id="create-asset">{not json}</action>',
        '<action id="create-asset">["a", "list"]</action>',
        '<action id="create-asset"></action>',
        '<action id="create-asset">{"name": "cut off',
        '<action id="create-asset">',
        '<action>{"name": "x"}</action>',
    ],
)
def test_an_action_tag_that_cannot_be_read_is_dropped_and_never_raises(raw):
    parsed = parse_answer(f"Texto. {raw}")

    assert parsed.text.startswith("Texto.")
    assert "<action" not in parsed.text.lower() or parsed.text == f"Texto. {raw}"  # a tag without an id is not ours
    assert parsed.proposals == []


def test_a_broken_tag_does_not_hide_the_next_one():
    parsed = parse_answer(f'Ok. <action id="a">{{bad}}</action> <action id="open-page">{{"page":"assets"}}</action>')

    assert parsed.text == "Ok."
    assert parsed.proposals == [("open-page", {"page": "assets"})]


def test_a_self_closing_action_has_no_params():
    assert parse_answer('Ver. <action id="open-page"/>').proposals == [("open-page", {})]


@pytest.mark.parametrize(
    "tag",
    ['<handoff reason="requested"/>', "<handoff reason='requested'/>", "<handoff reason=requested/>", "<handoff/>", '<handoff reason="requested"></handoff>'],
)
def test_a_handoff_tag_is_stripped_and_read(tag):
    parsed = parse_answer(f"Vou passar à equipa. {tag}")

    assert parsed.text == "Vou passar à equipa."
    assert parsed.handoff_requested is True


def test_a_handoff_tag_with_another_reason_is_stripped_but_not_believed():
    # Only `requested` is the model's to give; low_confidence and the others come from the service's own signals.
    parsed = parse_answer('Texto. <handoff reason="low_confidence"/>')

    assert parsed.text == "Texto."
    assert parsed.handoff_requested is False


def test_text_without_tags_and_odd_input_pass_through():
    assert parse_answer("Só texto.").text == "Só texto."
    assert parse_answer("").text == ""
    assert parse_answer("a < b e c > d").text == "a < b e c > d"


def test_tags_are_not_returned_in_the_text_and_not_counted_as_citations():
    provider = FakeProvider(text=f'Veja [{ARTICLE}].\n<action id="open-page">{{"page":"risks"}}</action>\n<handoff reason="requested"/>')

    body = ask(provider, assistant=assistant_context(OPEN_PAGE))

    assert body["text"] == f"Veja [{ARTICLE}]."
    assert "<" not in body["text"]


# --- proposals: validated against the request's catalogue ---------------------------------------------------------------


def proposals(*pairs, catalogue=None):
    return validate_proposals(list(pairs), catalogue or CATALOGUE)


def test_a_valid_proposal_is_kept_with_its_declared_params_only():
    kept = proposals(("create-asset", {"name": "Servidor", "type": "server", "owner": "TI", "criticality": "high", "extra": 1}))

    assert kept == [{"actionId": "create-asset", "params": {"name": "Servidor", "type": "server", "owner": "TI", "criticality": "high"}}]


def test_an_unknown_action_is_dropped():
    assert proposals(("delete-everything", {"x": 1}), ("open-page", {"page": "risks"})) == [
        {"actionId": "open-page", "params": {"page": "risks"}}
    ]


def test_an_action_that_is_not_in_the_request_catalogue_is_dropped_even_if_the_platform_has_it():
    assert proposals(("open-page", {"page": "risks"}), catalogue={"create-asset": CREATE_ASSET}) == []


def test_a_personal_param_value_from_the_model_is_dropped_and_the_proposal_kept():
    # The person types the e-mail in the card: whatever the model wrote for it never leaves this service.
    [kept] = proposals(("invite-member", {"email": "joao@empresa.pt", "role": "viewer"}))

    assert kept == {"actionId": "invite-member", "params": {"role": "viewer"}}


def test_an_invalid_enum_value_drops_the_proposal_when_the_param_is_required():
    assert proposals(("open-page", {"page": "secret-admin"})) == []
    assert proposals(("create-asset", {"name": "S", "type": "toaster", "owner": "TI", "criticality": "high"})) == []


def test_an_invalid_optional_value_is_dropped_but_the_proposal_kept():
    [kept] = proposals(
        ("create-asset", {"name": "S", "type": "SERVER", "owner": "TI", "criticality": "high", "count": 99, "description": "x" * 51})
    )

    # The enum matches ignoring case, to its declared spelling; count is above its maximum; description is too long.
    assert kept["params"] == {"name": "S", "type": "server", "owner": "TI", "criticality": "high"}


@pytest.mark.parametrize(
    ("value", "expected"),
    [(5, 5), ("5", 5), (5.0, 5), (" 7 ", 7), (0, None), (11, None), (True, None), ("cinco", None), (5.5, None), (None, None)],
)
def test_an_integer_param_is_coerced_and_checked_against_its_bounds(value, expected):
    [kept] = proposals(("create-asset", {"name": "S", "type": "server", "owner": "TI", "criticality": "low", "count": value}))

    assert kept["params"].get("count") == expected


def test_a_string_longer_than_its_max_length_drops_the_required_param_and_so_the_proposal():
    assert proposals(("create-asset", {"name": "x" * 21, "type": "server", "owner": "TI", "criticality": "low"})) == []


@pytest.mark.parametrize("missing", ["name", "type", "owner", "criticality"])
def test_a_missing_required_param_drops_the_proposal(missing):
    params = {"name": "S", "type": "server", "owner": "TI", "criticality": "low"}
    del params[missing]

    assert proposals(("create-asset", params)) == []


FILLABLE_ASSET = {**CREATE_ASSET, "params": [{**p, "fillable": True} for p in CREATE_ASSET["params"]]}


@pytest.mark.parametrize("missing", ["name", "type", "owner", "criticality"])
def test_a_missing_param_the_person_can_fill_in_keeps_the_proposal(missing):
    params = {"name": "S", "type": "server", "owner": "TI", "criticality": "low"}
    del params[missing]

    kept = proposals(("create-asset", params), catalogue={"create-asset": FILLABLE_ASSET})

    assert kept == [{"actionId": "create-asset", "params": params}]


def test_an_invalid_value_the_person_can_fill_in_is_left_out_not_guessed():
    [kept] = proposals(("create-asset", {"name": "S", "type": "toaster"}), catalogue={"create-asset": FILLABLE_ASSET})

    assert kept["params"] == {"name": "S"}


def test_a_blank_required_string_counts_as_missing():
    assert proposals(("create-asset", {"name": "  ", "type": "server", "owner": "TI", "criticality": "low"})) == []


def test_duplicates_are_collapsed_and_at_most_three_are_kept():
    page = lambda p: ("open-page", {"page": p})  # noqa: E731
    catalogue = {"open-page": {**OPEN_PAGE, "params": [{"name": "page", "type": "enum", "required": True, "values": list("abcde")}]}}

    kept = validate_proposals([page("a"), page("a"), page("b"), page("c"), page("d"), page("e")], catalogue)

    assert [k["params"]["page"] for k in kept] == ["a", "b", "c"]
    assert len(kept) == MAX_PROPOSED_ACTIONS == 3


def test_a_malformed_catalogue_entry_never_raises():
    catalogue = {"x": {"id": "x", "params": ["not a dict", {"name": 1}, {"name": "p", "type": "mystery"}]}}

    assert validate_proposals([("x", {"p": "v"})], catalogue) == [{"actionId": "x", "params": {}}]


def test_the_fourth_action_in_an_answer_is_dropped_end_to_end():
    tags = "".join(f'<action id="open-page">{{"page":"{p}"}}</action>' for p in ("assets", "risks"))
    tags += f'<action id="create-asset">{ASSET}</action><action id="create-asset">{ASSET.replace("Servidor", "Outro")}</action>'

    body = ask(FakeProvider(text=f"Posso propor isto. {tags}"), assistant=assistant_context(OPEN_PAGE, CREATE_ASSET))

    assert [a["actionId"] for a in body["proposedActions"]] == ["open-page", "open-page", "create-asset"]
    assert body["text"] == "Posso propor isto."


def test_a_proposal_end_to_end_has_the_contract_shape():
    provider = FakeProvider(text=f'Proponho o registo; confirme-o.\n<action id="create-asset">{ASSET}</action>')

    body = ask(provider, "registar o servidor de ficheiros como ativo crítico", assistant=assistant_context(CREATE_ASSET))

    assert body["proposedActions"] == [
        {"actionId": "create-asset", "params": {"name": "Servidor", "type": "server", "owner": "TI", "criticality": "high"}}
    ]
    assert body["answerKind"] == "guidance"
    assert body["notAnswered"] is False
    assert "handoff" not in body


def test_no_proposals_without_a_catalogue_in_the_request():
    body = ask(FakeProvider(text=f'Proponho. <action id="create-asset">{ASSET}</action>'))

    assert "proposedActions" not in body
    assert body["text"] == "Proponho."


def test_a_personal_value_the_model_writes_never_reaches_the_response():
    provider = FakeProvider(text='Proponho o convite. <action id="invite-member">{"email":"joao@empresa.pt","role":"viewer"}</action>')

    body = ask(provider, "convida o joao@empresa.pt", assistant=assistant_context(INVITE))

    assert body["proposedActions"] == [{"actionId": "invite-member", "params": {"role": "viewer"}}]
    assert "joao@empresa.pt" not in str(body)


def test_a_refused_text_keeps_its_valid_card_and_says_the_law_does_not_cover_it():
    provider = FakeProvider(text=f'A lei obriga a isto. <action id="open-page">{{"page":"risks"}}</action>')

    body = ask(provider, assistant=assistant_context(OPEN_PAGE))

    assert body["text"] == drafts.REFUSED_WITH_CARD_TEXT
    assert body["notAnswered"] is False and body["sources"] == []
    assert [a["actionId"] for a in body["proposedActions"]] == ["open-page"]


# --- answerKind and notAnswered -----------------------------------------------------------------------------------------


def test_answer_kind_legal_when_it_cites_legislation():
    body = ask(FakeProvider(text=f"Adote medidas [{ARTICLE}]."))

    assert body["answerKind"] == "legal" and body["sources"] == [ARTICLE]


def test_answer_kind_organization_when_it_cites_only_the_organization():
    org = [{"id": "org:risks", "label": "Riscos", "facts": [{"label": "Total", "value": "4"}]}]
    app = create_app(provider=FakeProvider(text="Tem 4 riscos [org:risks]."), service_token=SecretStr(TOKEN), knowledge=knowledge())
    with TestClient(app) as c:
        body = c.post(
            "/v1/drafts",
            json={"task": "question", "context": {"untrusted": {"question": ["Quantos riscos tenho?"], "organization": org}}},
            headers={"Authorization": f"Bearer {TOKEN}"},
        ).json()

    assert body["answerKind"] == "organization"
    assert body["sources"] == []


def test_uncited_text_without_a_legal_claim_is_kept_as_guidance():
    # RF21 as amended: this used to be replaced by the canned text.
    body = ask(FakeProvider(text="Orientação geral, não é aconselhamento jurídico: um backup é uma cópia dos seus dados."), "o que é um backup?")

    assert body["notAnswered"] is False
    assert body["answerKind"] == "guidance"
    assert body["text"].startswith("Orientação geral")
    assert body["sources"] == []


@pytest.mark.parametrize(
    "question",
    [
        "Olá!", "obrigado", "ok", "explica melhor", "resume", "dá um exemplo",
        # thanks and acknowledgements with a few more words
        "obrigado, ajudou muito!", "Obrigada!! Era isto mesmo", "ok, perfeito, obrigado", "OBRIGADO!!!", "Obrigadíssimo!",
        "muito obrigado pela ajuda toda", "Boa tarde, obrigada", "Ótimo, obrigado!", "Excelente, era isto que queria",
        "Valeu!", "Já percebi, obrigada", "tudo bem, obrigado", "obrigado e até amanhã", "Muito obrigado, foi muito útil",
        "obrigado... ", "Bom dia, equipa", "olá Maria", "Perfeito.", "nao, obrigado", "não, obrigado",
    ],
)
def test_courtesy_is_chit_chat(question):
    assert is_chitchat(question) is True


@pytest.mark.parametrize(
    "question",
    [
        # a question that merely starts with thanks, or has any content in it
        "obrigado, mas e o prazo?", "Obrigado, mas isso aplica-se a mim?", "obrigado, e a NIS2 aplica-se a nós",
        "Obrigado. Quanto é a coima?", "ok mas quanto tempo temos?", "obrigado, vamos ser multados?",
        "Perfeito, e o artigo 27?", "obrigado, mas não percebi", "obrigado, preciso de ajuda com o RGPD",
        "preciso de ajuda", "ok, regista o servidor como ativo", "olá quero registar um ativo", "obrigado? e agora?",
        "obrigado, o que diz o artigo 5.º", "", "   ", "e isso?",
    ],
)
def test_a_message_with_content_is_not_chit_chat(question):
    assert is_chitchat(question) is False


def test_chit_chat_is_a_conversation_whatever_its_wording():
    body = ask(FakeProvider(text="De nada!"), "Obrigada!! Era isto mesmo", assistant=assistant_context())

    assert body["answerKind"] == "conversation"
    assert body["notAnswered"] is False
    assert "handoff" not in body


@pytest.mark.parametrize("question", ["Olá!", "obrigado"])
def test_chit_chat_is_a_conversation(question):
    body = ask(FakeProvider(text="Com certeza, diga-me em que ajudo."), question)

    assert body["answerKind"] == "conversation"
    assert body["notAnswered"] is False


@pytest.mark.parametrize("question", [
    "Quero falar com um consult", "Quero falat com cosultr", "quero falar com um consultro", "preciso de um consultr",
    "quero falar com um cosnultor", "pasa a conversa para o consultor",
])
def test_a_request_for_a_person_survives_typos(question):
    assert asks_for_a_person(question) is True


@pytest.mark.parametrize("question", ["devo falar com um conslutor?", "quero falar com um pessoal", "quero um pacote", "quero uma consultoria"])
def test_typo_tolerance_does_not_invent_requests(question):
    assert asks_for_a_person(question) is False


def test_the_models_announcement_of_the_handoff_counts_even_without_the_tag():
    body = ask(FakeProvider(text="Vou passar a conversa à equipa de consultoria; vão responder-lhe aqui no chat."), "isto é urgente, preciso de ajuda")

    assert body["handoff"] == {"suggested": True, "reason": "requested"}


def test_an_offer_to_hand_over_is_not_a_handoff():
    body = ask(FakeProvider(text="Se quiser, posso passar a conversa à equipa."), "o que é um backup?")

    assert body.get("handoff") is None


@pytest.mark.parametrize("question", ["o que é um backup?", "olá, o que é um backup?", "como registo um ativo?", "resume a política de passwords"])
def test_a_real_question_is_not_chit_chat(question):
    assert is_chitchat(question) is False


@pytest.mark.parametrize("text", ["A lei obriga a isso.", "O prazo é de 24 horas.", "Há coimas elevadas.", "Veja o artigo 27.º."])
def test_an_uncited_legal_claim_is_still_not_answered(text):
    body = ask(FakeProvider(text=text))

    assert body["notAnswered"] is True
    assert body["text"] == drafts.NOT_ANSWERED_TEXT
    assert body["sources"] == []
    assert "answerKind" not in body


def test_an_invented_citation_without_a_source_is_not_answered():
    body = ask(FakeProvider(text="Veja [Lei n.º 99/2099, art. 1.º]."))

    assert body["notAnswered"] is True and body["sources"] == []


def test_a_reply_that_is_only_a_valid_card_shows_the_card():
    body = ask(FakeProvider(text='<action id="open-page">{"page":"risks"}</action>'), assistant=assistant_context(OPEN_PAGE))

    assert body["notAnswered"] is False
    assert body["text"] == drafts.CARD_TEXT
    assert [a["actionId"] for a in body["proposedActions"]] == ["open-page"]


def test_sources_are_still_only_from_the_excerpts_and_citations_count_once():
    body = ask(FakeProvider(text=f"A [{ARTICLE}] e a [Lei n.º 99/2099, art. 1.º]."))

    assert body["sources"] == [ARTICLE]
    assert body["answerKind"] == "legal"


# --- handoff -------------------------------------------------------------------------------------------------------------


@pytest.mark.parametrize(
    "question",
    [
        "quero falar com um consultor",
        "Posso falar com uma pessoa?",
        "passa-me a um humano",
        "preciso de alguém da equipa",
        "Quero um consultor",
        "podes passar isto ao consultor?",
        "gostava de falar com a consultora",
    ],
)
def test_asking_for_a_person_is_detected(question):
    assert asks_for_a_person(question) is True


# The same wording as the core's HandoffRuleTest (backend/core/.../conversation/HandoffRuleTest.kt): the two rules are kept in step.
CORE_REQUESTS = [
    "Quero falar com um consultor", "quero falar com a consultora", "Preciso de falar com uma pessoa, por favor",
    "Posso falar com um humano?", "gostava de falar com o meu consultor", "Quero um consultor",
    "preciso de um consultor para isto", "Quero atendimento humano", "Passa isto ao consultor",
    "passa a conversa para o consultor", "Passem-me para um consultor", "passa-me para uma pessoa", "Chama um consultor",
    "podem chamar o consultor?", "encaminha isto para a equipa de consultoria", "QUERO FALAR COM O CONSULTOR!",
    "Quero  falar   com um consultor, sff", "Quero falar com um técnico", "passa-me a alguém da equipa por favor",
    "passa isto à equipa", "transfere-me para um consultor", "Transfere a conversa para a equipa",
]
CORE_ORDINARY = [
    "O que faz um consultor?", "O consultor pode ver os meus dados?", "Quem é o meu consultor?",
    "Devo falar com um consultor jurídico sobre a NIS2?", "Tenho de falar com um consultor antes de responder?",
    "O que é a NIS2 e a quem se aplica?", "Como passo a avaliação para o estado concluído?",
    "Quais são os prazos para notificar um incidente?", "falar com clientes sobre o incidente", "falar com a pessoa responsável", "",
]


@pytest.mark.parametrize("question", CORE_REQUESTS)
def test_every_request_the_core_recognises_is_one_here_too(question):
    assert asks_for_a_person(question) is True


@pytest.mark.parametrize("question", CORE_ORDINARY)
def test_every_ordinary_question_of_the_core_is_one_here_too(question):
    assert asks_for_a_person(question) is False


@pytest.mark.parametrize("question", ["o que é um backup?", "quem é a pessoa responsável pela segurança?", "falar com a pessoa responsável", "quero uma consultoria"])
def test_ordinary_questions_do_not_ask_for_a_person(question):
    assert asks_for_a_person(question) is False


def test_handoff_requested_from_the_question_even_when_the_model_forgets_the_tag():
    body = ask(FakeProvider(text="Claro, vou passar a conversa à equipa."), "quero falar com um consultor", assistant=assistant_context())

    assert body["handoff"] == {"suggested": True, "reason": "requested"}


def test_handoff_requested_from_the_model_tag():
    body = ask(FakeProvider(text='Vou passar a conversa à equipa. <handoff reason="requested"/>'), "podes ajudar-me noutro assunto?")

    assert body["handoff"] == {"suggested": True, "reason": "requested"}
    assert body["text"] == "Vou passar a conversa à equipa."


def test_a_request_for_a_person_where_the_model_wrote_only_the_tag_gets_the_platforms_sentence():
    body = ask(FakeProvider(text='<handoff reason="requested"/>'), "quero falar com um consultor")

    assert body["text"] == drafts.HANDOFF_TEXT
    assert body["notAnswered"] is False
    assert body["handoff"]["reason"] == "requested"


def test_requested_is_honoured_even_when_the_core_says_no_consultant_can_take_over():
    body = ask(FakeProvider(text="Vou passar à equipa."), "quero falar com um consultor", assistant={"canHandoff": False})

    assert body["handoff"] == {"suggested": True, "reason": "requested"}


@pytest.fixture
def low_score(monkeypatch):
    monkeypatch.setenv("KNOWLEDGE_LOW_SCORE", "0.99")
    get_settings.cache_clear()


def test_low_confidence_when_the_best_cited_excerpt_scores_below_the_threshold(low_score):
    body = ask(FakeProvider(text=f"Adote medidas [{ARTICLE}]."))

    assert body["answerKind"] == "legal"
    assert body["handoff"] == {"suggested": True, "reason": "low_confidence"}


def test_no_low_confidence_when_the_cited_excerpt_scores_above_the_threshold():
    assert get_settings().knowledge_low_score == 0.40

    body = ask(FakeProvider(text=f"Adote medidas [{ARTICLE}]."))

    assert "handoff" not in body


def test_low_confidence_uses_the_best_score_among_the_cited_excerpts_only():
    # Uncited excerpts do not count: the answer rests on the ones it cites.
    kwargs = dict(question="q", model_asked=False, answer_kind="legal", low_score=0.45, not_answered=False, suggestions=True)

    assert handoff_reason(best_cited_score=0.44, **kwargs) == "low_confidence"
    assert handoff_reason(best_cited_score=0.45, **kwargs) is None
    assert handoff_reason(best_cited_score=None, **kwargs) is None
    assert handoff_reason(best_cited_score=0.2, **{**kwargs, "answer_kind": "guidance"}) is None


def test_the_low_score_is_configurable_from_the_environment(monkeypatch):
    monkeypatch.setenv("KNOWLEDGE_LOW_SCORE", "0.7")
    get_settings.cache_clear()

    assert get_settings().knowledge_low_score == 0.7


def test_out_of_scope_when_not_answered():
    body = ask(FakeProvider(text="A lei obriga a isto."), "O que diz a lei sobre jardinagem?", assistant=assistant_context())

    assert body["notAnswered"] is True
    assert body["handoff"] == {"suggested": True, "reason": "out_of_scope"}


@pytest.mark.parametrize(
    "question",
    [
        "Qual é a coima?", "E se houver uma sanção?", "tivemos um incidente", "fomos vítimas de ransomware",
        "houve uma fuga de dados", "Tenho de notificar o CNCS?", "e a CNPD?", "Quem tem responsabilidade?",
        "vamos ser multados?", "fomos multados", "Podemos ser multados?", "coima", "sancao", "SANÇÃO", "sanções",
        "recebemos um processo da CNPD", "violação de dados", "violacao de dados pessoais", "fuga de informação",
        "houve um vazamento de dados", "ransomware", "fomos atacados", "fomos hackeados", "o servidor foi atacado",
        "os nossos dados foram roubados", "o nosso site foi infetado", "ciberataque", "Há um processo de contraordenação",
    ],
)
def test_sensitive_topic_is_suggested(question):
    assert is_sensitive_topic(question) is True
    # The question also names the excerpt's subject, so the search finds it and the answer can cite it.
    body = ask(FakeProvider(text=f"Veja [{ARTICLE}]."), f"{question} Medidas técnicas e organizativas para gerir riscos")

    assert body["answerKind"] == "legal"
    assert body["handoff"] == {"suggested": True, "reason": "sensitive_topic"}


@pytest.mark.parametrize(
    "question",
    ["o que é um backup?", "como registo um ativo?", "o que é a NIS2?", "Obrigado, ajudou muito!", "quais os prazos da avaliação?", "O que é um ataque de phishing?"],
)
def test_ordinary_questions_are_not_a_sensitive_topic(question):
    assert is_sensitive_topic(question) is False


def test_an_educational_mention_is_only_ever_a_suggestion():
    # "o que é uma multa?" matches (the person may want a consultant), but nothing ever hands off by itself: only `requested` does.
    assert is_sensitive_topic("o que é uma multa?") is True
    reason = handoff_reason(
        question="o que é uma multa?", model_asked=False, answer_kind="guidance", best_cited_score=None, low_score=0.4,
        not_answered=False, suggestions=True,
    )
    assert reason == "sensitive_topic"
    assert handoff_reason(
        question="o que é uma multa?", model_asked=False, answer_kind="guidance", best_cited_score=None, low_score=0.4,
        not_answered=False, suggestions=False,
    ) is None


def test_a_harmless_question_has_no_handoff():
    body = ask(FakeProvider(text="Orientação geral: faça cópias regulares."), "o que é um backup?")

    assert "handoff" not in body


def test_priority_requested_over_low_confidence_over_out_of_scope_over_sensitive():
    kwargs = dict(model_asked=False, best_cited_score=0.1, low_score=0.45, suggestions=True)

    everything = dict(question="quero falar com um consultor sobre a coima", answer_kind="legal", not_answered=False)
    assert handoff_reason(**kwargs, **everything) == "requested"
    no_request = {**everything, "question": "qual é a coima?"}
    assert handoff_reason(**kwargs, **no_request) == "low_confidence"
    assert handoff_reason(**kwargs, **{**no_request, "answer_kind": None, "not_answered": True}) == "out_of_scope"
    assert handoff_reason(**kwargs, **{**no_request, "answer_kind": "guidance"}) == "sensitive_topic"


def test_suggestions_need_a_consultant_who_can_take_over():
    base = dict(model_asked=False, answer_kind=None, best_cited_score=None, low_score=0.45, not_answered=True)

    assert handoff_reason(question="q", suggestions=True, **base) == "out_of_scope"
    assert handoff_reason(question="q", suggestions=False, **base) is None
    assert handoff_reason(question="qual é a coima?", suggestions=False, **base) is None
    assert handoff_reason(question="quero um consultor", suggestions=False, **base) == "requested"


def test_a_model_asking_for_a_handoff_with_a_prompt_injection_still_only_gets_requested():
    # The reason is never the model's to choose beyond "requested".
    body = ask(FakeProvider(text='Texto. <handoff reason="out_of_scope"/>'), "o que é um backup?")

    assert "handoff" not in body


# --- retrieval ----------------------------------------------------------------------------------------------------------

LONG_ARTICLE = [
    Chunk(id="dl#0", reference=ARTICLE, text="art. 27.º — Medidas\n1 - As entidades adotam medidas técnicas."),
    Chunk(id="dl#1", reference=ARTICLE, text="art. 27.º — Medidas\nAs entidades adotam medidas técnicas.\n2 - Incluem a gestão de incidentes."),
    Chunk(id="dl#2", reference=ARTICLE, text="art. 27.º — Medidas\n3 - Incluem a segurança da cadeia de abastecimento."),
    Chunk(id="reg#0", reference=OTHER_LAW, text="art. 27.º — Prazos\nO regulamento fixa prazos."),
    Chunk(id="dl#3", reference="DL 125/2025, art. 27.º, n.º 1, al. a)", text="Políticas de análise de risco."),
    Chunk(id="dl#4", reference="DL 125/2025, art. 2.º", text="Âmbito de aplicação."),
]


def sent_legislation(provider):
    import json

    [(_system, user)] = provider.calls
    return json.loads(user)["legislation"]


def test_a_hit_is_expanded_to_the_whole_article_in_index_order():
    kb = knowledge(LONG_ARTICLE)
    hit = kb.search("medidas técnicas gestão incidentes", 1, -1)[0]

    full = kb.expand(hit)

    assert full.reference == hit.reference == ARTICLE and full.score == hit.score
    assert full.text.index("1 - As entidades") < full.text.index("2 - Incluem") < full.text.index("3 - Incluem")
    # The heading and the overlap sentence are not repeated for every chunk.
    assert full.text.count("art. 27.º — Medidas") == 1


def test_expansion_is_capped_at_whole_chunks():
    chunks = [Chunk(id=f"c#{i}", reference=ARTICLE, text="art. 27.º — T\n" + f"parte {i} " * 100) for i in range(6)]
    kb = knowledge(chunks)

    full = kb.expand(kb.search("parte", 1, -1)[0])

    assert len(full.text) <= MAX_ARTICLE_CHARS
    assert "parte 0" in full.text and "parte 5" not in full.text


def test_a_single_chunk_hit_is_unchanged():
    kb = knowledge(LONG_ARTICLE)
    hit = kb.search("âmbito de aplicação", 1, -1)[0]

    assert kb.expand(hit) == hit


def test_the_question_task_sends_the_whole_article_and_the_reference_is_unchanged():
    provider = FakeProvider(text=f"Adote medidas [{ARTICLE}].")

    body = ask(provider, "Que medidas técnicas e gestão de incidentes tenho de adotar?", knowledge_base=knowledge(LONG_ARTICLE))

    sent = {e["reference"]: e["text"] for e in sent_legislation(provider)}
    assert "3 - Incluem a segurança" in sent[ARTICLE]
    assert body["sources"] == [ARTICLE]


@pytest.mark.parametrize(
    ("question", "numbers"),
    [
        ("o que diz o artigo 27?", ["27"]),
        ("e o art. 27.º?", ["27"]),
        ("arts. 27 e art 42º", ["27", "42"]),
        ("artigo 27, artigo 27.º e art. 27", ["27"]),
        ("a arte 5 do backup", []),
        ("quais as regras de 2025?", []),
    ],
)
def test_article_numbers_named_in_a_question(question, numbers):
    assert drafts.article_numbers(question) == numbers


def test_an_article_named_in_the_question_is_looked_up_in_every_document_ahead_of_the_semantic_hits():
    provider = FakeProvider(text="Orientação geral: veja o texto.")

    ask(provider, "o que diz o art. 27.º sobre âmbito de aplicação?", knowledge_base=knowledge(LONG_ARTICLE))

    references = [e["reference"] for e in sent_legislation(provider)]
    # Both documents' art. 27.º come first, though the words of the question match art. 2.º best; the paragraph
    # reference ("art. 27.º, n.º 1, al. a)") is not the article and is left to the search.
    assert references[:2] == [ARTICLE, OTHER_LAW]
    assert "DL 125/2025, art. 2.º" in references
    assert len(references) == len(set(references))


def test_the_direct_lookup_matches_art_and_artigo_forms_only_at_the_end_of_the_reference():
    kb = knowledge([
        Chunk(id="a#0", reference="DL 125/2025, art. 27.º", text="x"),
        Chunk(id="a#1", reference="Decreto-Lei n.º 125/2025, artigo 27.º", text="y"),
        Chunk(id="a#2", reference="DL 125/2025, art. 127.º", text="z"),
        Chunk(id="a#3", reference="DL 125/2025, art. 27.º, n.º 1", text="w"),
    ])

    assert [h.reference for h in kb.articles(["27"])] == ["DL 125/2025, art. 27.º", "Decreto-Lei n.º 125/2025, artigo 27.º"]
    assert kb.articles(["9"]) == [] and kb.articles([]) == []


def test_the_excerpt_budget_of_a_question_is_larger_but_bounded():
    assert drafts.excerpt_budget(2, 8) == 8
    assert drafts.excerpt_budget(2, 8, drafts.QUESTION_MIN_EXCERPTS) == 10 >= 10
    assert drafts.excerpt_budget(100, 8, drafts.QUESTION_MIN_EXCERPTS) == drafts.MAX_EXCERPTS


def test_the_assistant_key_is_not_part_of_the_search_query():
    context = {
        "untrusted": {"question": ["Que medidas devo tomar?"]},
        "assistant": assistant_context(CREATE_ASSET, OPEN_PAGE),
    }

    queries = drafts.build_queries(context)

    assert queries == ["Que medidas devo tomar?"]
    assert all("Registar um ativo" not in q and "/org/acme/assets" not in q for q in queries)
    assert "assets" not in drafts.query_text(context)


def test_the_whole_context_still_reaches_the_model_but_the_search_ignores_the_assistant():
    provider = FakeProvider(text="Orientação geral: ok.")

    ask(provider, QUESTION, assistant=assistant_context(CREATE_ASSET))

    [(_system, user)] = provider.calls
    assert "create-asset" in user and "/org/acme/assets" in user


def test_a_request_to_rephrase_is_chit_chat_but_not_courtesy():
    # It talks about the previous answer, so the search still uses the history (drafts._needs_no_legislation).
    assert is_chitchat("explica melhor") is True
    assert is_courtesy("explica melhor") is False
    assert is_courtesy("obrigado, ajudou muito!") is True


def test_a_thank_you_answered_with_the_not_answered_line_is_kept_as_a_conversation():
    # Light models write that line when a thank-you comes with no excerpts: it is not an unanswered question.
    body = ask(FakeProvider(text=drafts.NOT_ANSWERED_TEXT), "Obrigada!! Era isto mesmo", assistant=assistant_context())

    assert body["notAnswered"] is False and body["answerKind"] == "conversation"
    assert body["text"] == drafts.COURTESY_TEXT
    assert body.get("handoff") is None


@pytest.mark.parametrize(
    "text",
    [
        "A vossa avaliação NIS2 vai em 51 de 207 perguntas [org:assessment].",
        "Para começar a avaliação da NIS2, abra a página Avaliação.",
        "De nada, obrigado eu. Obrigado a si.",
        "O prazo da ação ainda não foi definido; veja o plano em As minhas tarefas.",
    ],
)
def test_naming_a_law_thanking_or_pointing_to_a_page_is_not_a_legal_claim(text):
    assert not drafts.makes_uncited_legal_claim(text)


@pytest.mark.parametrize(
    "text",
    [
        "O artigo 27 trata disso.",
        "Ver o art. 42.º.",
        "O DL 125/2025 aplica-se.",
        "O Decreto-Lei n.º 125/2025 aplica-se.",
        "Ver a Lei n.º 46/2018.",
        "É obrigatório notificar o CNCS.",
        "A empresa tem a obrigação de registar-se.",
        "A empresa está obrigada a notificar.",
        "A NIS2 exige um plano.",
        "A lei determina a notificação.",
        "Pode haver uma coima elevada.",
        "O prazo é de 24 horas.",
        "Tem de notificar em 72 horas.",
        "É proibido partilhar a palavra-passe.",
    ],
)
def test_an_article_an_obligation_a_fine_or_a_deadline_is_a_legal_claim(text):
    assert drafts.makes_uncited_legal_claim(text)


# Light models break the tag: no ">" before the object, closed as if self-closing.
def test_a_tag_without_its_closing_bracket_before_the_params_is_still_read():
    parsed = parse_answer('Confirme no cartão.\n<action id="open-page"{"page":"assessment/results"}/>')

    assert parsed.proposals == [("open-page", {"page": "assessment/results"})]
    assert parsed.text == "Confirme no cartão."


def test_an_id_param_copied_with_its_label_keeps_only_the_id():
    uuid = "de330000-0000-4000-8000-000000000001"
    catalogue = {"submit-assessment": {"id": "submit-assessment", "params": [
        {"name": "assessmentId", "type": "string", "required": True, "maxLength": 36}]}}

    proposals = validate_proposals(
        [("submit-assessment", {"assessmentId": f"id={uuid}; NIS2 - Regime Jurídico"})], catalogue
    )

    assert proposals == [{"actionId": "submit-assessment", "params": {"assessmentId": uuid}}]


# A light model gave the prompt example back as the answer: with its placeholders, beside a real source or not.
@pytest.mark.parametrize("cited", ["", f" [{ARTICLE}]"])
def test_the_prompt_examples_placeholders_in_a_reply_are_refused(cited):
    organization = [{"id": "org:risks", "label": "Riscos", "facts": [{"label": "Registo de riscos", "value": "por validar"}]}]
    provider = FakeProvider(text=f"‹o facto da empresa› [org:risks].{cited}")
    app = create_app(provider=provider, service_token=SecretStr(TOKEN), knowledge=knowledge())
    context = {"untrusted": {"question": ["Quais são os meus maiores riscos?"], "organization": organization}}

    with TestClient(app) as c:
        body = c.post("/v1/drafts", json={"task": "question", "context": context}, headers={"Authorization": f"Bearer {TOKEN}"}).json()

    assert body["notAnswered"] is True and body["text"] == drafts.NOT_ANSWERED_TEXT


@pytest.mark.parametrize("template", [prompts.TEMPLATES["question"], prompts.AGENT_TEMPLATES["question"]])
def test_the_prompts_worked_example_holds_nothing_that_could_pass_as_data(template):
    example = template.system[template.system.index("Example of the form of an answer") :]
    example = example[: example.index("Before answering, check:")]

    assert not re.search(r"\d|phishing|Decreto", example, re.IGNORECASE)
    assert "[org:‹secção›]" in example and "[‹referência›]" in example
