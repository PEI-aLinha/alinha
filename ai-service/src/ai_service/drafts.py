"""POST /v1/drafts (contracts/ai/ai-service.v1.yaml).

The service only drafts: it returns text with provenance and never writes
platform data (RNF11). The context arrives already redacted by the core (RNF13).
Each draft is grounded on excerpts of the reference legislation, searched in the
read-only knowledge base. `sources` lists the references of the excerpts the draft
cites (RNF14), not every excerpt it was given.
Tasks with a structured answer (roadmap, explanation) also return `items`, one per
action of context.actions, checked by ai_service.structured.
"""

import json
import logging
import re
from dataclasses import replace
from datetime import UTC, datetime
from typing import Any, Literal

from fastapi import APIRouter, Depends
from fastapi.concurrency import run_in_threadpool
from pydantic import BaseModel, ConfigDict, Field, field_validator
from pydantic.alias_generators import to_camel

from ai_service.assistant import (
    MAX_PROPOSED_ACTIONS,
    asks_for_a_person,
    can_handoff,
    catalogue_of,
    handoff_reason,
    is_chitchat,
    is_courtesy,
    parse_answer,
    validate_proposals,
)
from ai_service.auth import require_service_token
from ai_service.config import Settings, get_settings
from ai_service.deps import get_knowledge, get_provider
from ai_service.usage import UsageMeter, UsageReport
from ai_service.errors import UnknownTask
from ai_service.knowledge.index import Hit, KnowledgeBase
from ai_service.knowledge.lexical import has_topic
from ai_service.policy import POLICY_TASK, check_policy_context, policy_queries
from ai_service.risk_scenario import (
    RiskScenario,
    check_risk_scenario_context,
    parse_risk_scenario,
)
from ai_service.risk_scenario import render_text as render_risk_scenario_text
from ai_service.prompts import PromptTemplate, get_template
from ai_service.providers.base import LlmProvider
from ai_service.question_context import check_question_context
from ai_service.structured import DraftItem, actions_of, parse_items, render_text

router = APIRouter(prefix="/v1", dependencies=[Depends(require_service_token)])
log = logging.getLogger(__name__)

# Real contexts are a few levels deep (organization -> controls -> answers). Deeper nesting is
# a bug or abuse, and very deep values are costly to serialise for the LLM.
MAX_CONTEXT_DEPTH = 20

# The embedding model reads only its first 128 tokens (about 400 characters of Portuguese) and drops the rest, so a
# longer query would be cut anyway. Each gap gets its own query instead (build_queries).
MAX_QUERY_CHARS = 400
# Lists in the context whose items each get their own search query.
QUERY_LISTS = ("gaps", "controls", "actions")
# Bounds the embedding work of one request.
MAX_QUERIES = 64
# Excerpts sent to the LLM: at least KNOWLEDGE_TOP_K, and EXCERPTS_PER_QUERY for each gap, so a context with many gaps
# does not leave most of them without legislation; the per-gap share stops at MAX_EXCERPTS (about 3000 tokens).
EXCERPTS_PER_QUERY = 2
MAX_EXCERPTS = 24
# A chat question searches for at least this many excerpts (a question is one or two queries, so KNOWLEDGE_TOP_K = 8 left
# little room once an article the person names is looked up directly), still within MAX_EXCERPTS. Each hit is expanded to
# its whole article (KnowledgeBase.expand, at most MAX_ARTICLE_CHARS = 2500 characters): up to 10 x 2,500 characters, about
# 7,000 tokens of excerpts in the worst case; the typical article is much shorter.
QUESTION_MIN_EXCERPTS = 10
# An article the question names: "artigo 27", "art. 27.º", "arts. 27 e 28". At most this many are looked up directly.
_ARTICLE_NUMBER = re.compile(r"(?<!\w)art(?:igos?|s?\.)?\s*(\d{1,3})(?!\d)", re.IGNORECASE)
MAX_ARTICLE_LOOKUPS = 3

# The text of a request for a person when the model wrote only the tag: the platform's own sentence.
HANDOFF_TEXT = "Vou passar a conversa à equipa de consultoria. Vão responder-lhe aqui no chat."
# Opens each placeholder of the prompt's worked example (prompts._QUESTION_EXAMPLE_V7); Portuguese quotes with « ».
EXAMPLE_PLACEHOLDER = "‹"
CARD_TEXT = "Pode avançar com a sugestão abaixo."
REFUSED_WITH_CARD_TEXT = (
    "Não encontrei essa explicação na legislação de referência da plataforma, mas pode avançar com a sugestão abaixo."
)
COURTESY_TEXT = "Estou aqui para ajudar. Se tiver outra pergunta, diga."

# FR21: the platform's own answer when the reference legislation does not cover the question. Produced here, never by
# the model: a canned text a model could imitate is not a guarantee.
NOT_ANSWERED_TEXT = "Não tenho essa informação na legislação de referência da plataforma."
# The only task whose empty answer becomes NOT_ANSWERED_TEXT: a roadmap without sources is still a roadmap draft.
QUESTION_TASK = "question"

# Ids, statuses, levels and answers say nothing about the legislation ("gap", "partial", "no", a UUID): left out.
_SKIPPED_KEY = re.compile(r"^(id|status|level|answer)$|_id$|[a-z]Id$", re.IGNORECASE)
_UUID = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", re.IGNORECASE)
_SPACES = re.compile(r"\s+")
_CITATION = re.compile(r"\[([^\[\]]+)\]")
# `[text](url)`: a Markdown link, whose text is not a citation.
_MARKDOWN_LINK = re.compile(r"\[([^\[\]]*)\]\([^()\s]*\)")
# An act number after the kind of act ("DL 125/2025", "Lei n.º 46/2018"), or an article or annex: what every legal
# reference has and a placeholder has not. The kind of act is required so that a date such as "06/2026" is not taken
# for an act number. Every repetition is bounded, so a long bracket (LLM output) cannot make it backtrack
# polynomially. Same as REFERENCE_SHAPE in the core's AiOutputChecks ([^\W\d_] is a letter).
_REFERENCE_SHAPE = re.compile(
    r"(?<![^\W\d_])(?:lei|dl|decreto(?:-lei)?|regulamento|diretiva|resolução|portaria|despacho|n\.º)(?![^\W\d_])"
    r"[^/\d]{0,40}\d{1,6}/\d{2,4}"
    r"|(?<![^\W\d_])(?:art\.|artigos?(?![^\W\d_])|anexos?(?![^\W\d_]))"
)


def nesting_depth(value: Any) -> int:
    """Nesting depth of dicts/lists, computed iteratively (no recursion on hostile input)."""
    deepest = 0
    stack: list[tuple[Any, int]] = [(value, 1)]
    while stack:
        current, level = stack.pop()
        if isinstance(current, dict):
            deepest = max(deepest, level)
            stack.extend((v, level + 1) for v in current.values())
        elif isinstance(current, list):
            deepest = max(deepest, level)
            stack.extend((v, level + 1) for v in current)
    return deepest


def query_text(value: Any) -> str:
    """The strings in ``value``, in key order, joined by spaces and capped at MAX_QUERY_CHARS.

    Iterative like nesting_depth. Numbers, booleans, keys, ids, statuses, levels and answers are left out: they carry no meaning for
    the search, and in a query cut at the model's limit they would push out the words that do.
    """
    parts: list[str] = []
    if isinstance(value, dict) and "assistant" in value:
        # What the core lets the assistant do (its action catalogue, the page's route) is not about the legislation: it
        # would only pollute the search.
        value = {k: v for k, v in value.items() if k != "assistant"}
    stack: list[Any] = [value]
    while stack:
        current = stack.pop()
        if isinstance(current, str):
            text = current.strip()
            if text and not _UUID.match(text):
                parts.append(text)
        elif isinstance(current, dict):
            keys = sorted((k for k in current if not _SKIPPED_KEY.search(str(k))), reverse=True)
            stack.extend(current[k] for k in keys)
        elif isinstance(current, list):
            stack.extend(reversed(current))
    return " ".join(parts)[:MAX_QUERY_CHARS].strip()


# The embedding model does not know the acronym "NIS2": it reads it as "NIST" and returns the NIST annexes, never the
# article that says the decree-law transposes the directive. A question that names one of these is also searched with
# the words the legislation uses for it.
_ACRONYM_QUERIES: tuple[tuple[re.Pattern[str], str], ...] = (
    (
        re.compile(r"\bnis[\s-]?2\b|\bdiretiva\s+sri\s*2\b", re.IGNORECASE),
        "Diretiva (UE) 2022/2555 transposição regime jurídico da cibersegurança objeto",
    ),
)


def _acronym_queries(question: str) -> list[str]:
    """Extra queries for the acronyms in the question that the embedding model cannot match to the legislation."""
    return [query for pattern, query in _ACRONYM_QUERIES if pattern.search(question)]


def _question_first(context: dict[str, Any]) -> list[str]:
    """The free-form question as its own query.

    A question context also carries the page's title and the control's requirements, and those come first when the
    whole context is joined in key order: the question used to be cut at MAX_QUERY_CHARS on the longest pages, so the
    search never saw it. It is short, so it is searched on its own, ahead of everything else.
    """
    untrusted = context.get("untrusted")
    if not isinstance(untrusted, dict) or "question" not in untrusted:
        return []
    question = query_text(untrusted["question"])
    previous = _last_user_turn(untrusted.get("history"))
    # A follow-up ("e isso aplica-se a mim?") names nothing the search can use: also search it with the question
    # it follows. The follow-up is kept whole; the previous question gets what is left of the budget, so a long
    # earlier question never pushes the follow-up out of the query.
    budget = MAX_QUERY_CHARS - len(question) - 1
    expansions = _acronym_queries(question)
    if not previous or budget <= 0:
        return [question, *expansions]
    combined = f"{previous[:budget].strip()} {question}".strip()
    # A follow-up that names nothing at all ("e o prazo?") searched on its own only returns what its one word touches.
    if is_chitchat(question) or not has_topic(question):
        return [combined, *expansions]
    return [question, *expansions, combined]


def _last_user_turn(history: Any) -> str:
    """The text of the person's latest earlier question, or "" when the conversation has none."""
    if not isinstance(history, list):
        return ""
    for turn in reversed(history):
        if isinstance(turn, dict) and turn.get("role") == "user" and isinstance(turn.get("text"), str):
            return turn["text"].strip()
    return ""


def _needs_no_legislation(context: dict[str, Any]) -> bool:
    """Whether a chat message has nothing to search for: courtesy ("obrigado, ajudou muito!"), or a question that names
    nothing ("e o prazo?") or only asks to rephrase ("explica melhor") with no earlier question to complete it.

    Searching a thanks only returns whatever the history's last question touches (the person did not ask about it again), and
    a bare follow-up only noise: the answer is then a conversation, or asks the person what they mean.
    """
    untrusted = context.get("untrusted")
    if not isinstance(untrusted, dict) or "question" not in untrusted:
        return False
    question = query_text(untrusted["question"])
    if is_courtesy(question):
        return True
    # "explica melhor" or "e o prazo?" with nothing earlier to explain or complete.
    return not _last_user_turn(untrusted.get("history")) and (is_chitchat(question) or not has_topic(question))


def build_queries(context: dict[str, Any]) -> list[str]:
    """What to search the legislation for: one query per item of the context's gaps (or controls).

    A chat message that needs no legislation (see _needs_no_legislation) gives no query at all.
    A context without those lists gives one query from all its text, and a free-form question always gets its own
    query first. Empty and repeated queries are dropped.
    """
    if _needs_no_legislation(context):
        return []
    items = [item for key in QUERY_LISTS if isinstance(context.get(key), list) for item in context[key]]
    queries = [query_text(item) for item in items] if items else [query_text(context)]
    return list(dict.fromkeys(q for q in _question_first(context) + queries if q))[:MAX_QUERIES]


def excerpt_budget(queries: int, top_k: int, floor: int = 0) -> int:
    """How many excerpts to search for, given the number of queries and the configured minimum.

    ``floor`` raises that minimum for a task that wants more (the chat question: QUESTION_MIN_EXCERPTS); the result stays
    within MAX_EXCERPTS unless the configured ``top_k`` itself is larger.
    """
    return max(top_k, min(MAX_EXCERPTS, max(floor, EXCERPTS_PER_QUERY * queries)))


def article_numbers(question: str) -> list[str]:
    """The article numbers a question names ("artigo 27", "art. 27.º"), each once, at most MAX_ARTICLE_LOOKUPS."""
    return list(dict.fromkeys(_ARTICLE_NUMBER.findall(question)))[:MAX_ARTICLE_LOOKUPS]


def question_text(context: dict[str, Any]) -> str:
    """The free-form question of a question context, or ""."""
    untrusted = context.get("untrusted")
    return query_text(untrusted["question"]) if isinstance(untrusted, dict) and "question" in untrusted else ""


def _normalise(text: str) -> str:
    return _SPACES.sub(" ", text).casefold()


def cited_references(text: str, hits: list[Hit]) -> list[str]:
    """References of the excerpts the draft cites, in hit order, each once.

    The prompt asks for the reference in brackets. A reference counts as cited only when a bracketed citation, or one
    of its ";"-separated parts ("[A; B]" cites A and B), equals it (case and spacing ignored). Equality, not a substring
    test: "art. 27.º" is a prefix of "art. 27.º, n.º 1" and must not count when only the longer one is cited.
    The text of a Markdown link ("[texto](url)") is not a citation. Nothing outside the excerpts can be returned.
    """
    cited = _citations(text)
    return list(dict.fromkeys(h.reference for h in hits if _normalise(h.reference).strip() in cited))


def _citations(text: str) -> set[str]:
    """Every bracketed citation outside Markdown links, split on ";" ("[A; B]" cites A and B), normalised."""
    plain = _MARKDOWN_LINK.sub(lambda m: m.group(1), text)
    return {_normalise(part).strip() for group in _CITATION.findall(plain) for part in group.split(";")}


def _link_texts(text: str) -> set[str]:
    """The text of every Markdown link, split and normalised like _citations: it must not show a made-up reference."""
    return {_normalise(part).strip() for group in _MARKDOWN_LINK.findall(text) for part in group.split(";")}


# What makes a text a legal statement: an article or act, an obligation, a prohibition, a penalty or a deadline. Naming
# a law ("a sua avaliação NIS2"), thanking ("obrigado") or an undated "prazo" is not one: refusing those threw away
# ordinary answers about the platform and the organization. An answer that cites only the organization's data states
# facts about the company; one that also states the law must cite an excerpt for it (ADR 0017).
# Same pattern as the core's LEGAL_MARKER (AiOutputChecks.kt).
_LEGAL_MARKER = re.compile(
    r"(?<!\w)(?:"
    r"art\.\s*\d+|artigos?\s+\d+|anexos?\s+(?:[ivx]+|\d+)|"
    r"(?:lei|dl|decreto(?:-lei)?|regulamento|diretiva|portaria)[^/\d.!?]{0,30}(?:\.\s*[º°]\s*)?\d{1,6}/\d{2,4}|"
    r"obrigatóri[oa]s?|obrigatoriedade|obrigação|obrigações|obriga|obrigam|"
    r"obrigad[oa]s?\s+(?:por\s+lei|a\s+\w+r(?:-\w+)?)|"
    r"exige|exigem|exigid[oa]s?|proibid[oa]s?|proíbem?|coimas?|multas?|sanção|sanções|"
    r"(?:a lei|o decreto-lei|o regulamento|a diretiva|o rgpd|o gdpr|a nis\s?2|o ai act)\s+"
    r"(?:diz|prevê|determina|impõe|estabelece|permite|requer)|"
    r"(?:em|de|até)\s+\d+\s*(?:horas|dias|h)"
    r")(?!\w)",
    re.IGNORECASE,
)


def makes_uncited_legal_claim(text: str) -> bool:
    """Whether text, its bracketed citations left out, speaks of the law: refused when it cites no legislation excerpt."""
    return _LEGAL_MARKER.search(_CITATION.sub(" ", text)) is not None


def looks_like_reference(citation: str) -> bool:
    """Whether a citation is shaped like a legal reference: an act number, an article or an annex."""
    return _REFERENCE_SHAPE.search(_normalise(citation)) is not None


def invented_citations(text: str, sources: list[str]) -> int:
    """How many bracketed citations look like a legal reference but are not one of `sources`.

    The text of a Markdown link is checked too: "[Lei 99/2099](url)" still shows a made-up reference. The core refuses
    a draft with any of them (AiOutputChecks, CITATION_NOT_A_SOURCE). Other brackets, such as a placeholder
    ("[Nome da empresa]"), a note ("[1]") or a date ("[até 06/2026]"), are left alone on both sides.
    """
    listed = {_normalise(s).strip() for s in sources}
    return sum(1 for c in _citations(text) | _link_texts(text) if looks_like_reference(c) and c not in listed)


def with_action_references(
    hits: list[Hit], actions: list[dict[str, Any]], knowledge: KnowledgeBase, budget: int
) -> list[Hit]:
    """The excerpt of each action's own ``reference``, then the search ``hits``: at most ``budget`` in all.

    The prompt shows each action's reference and asks for citations in brackets. Without its excerpt among the
    legislation, citing it would make a bracket shaped like a reference that is not a source, and the core would refuse
    the whole draft (CITATION_NOT_A_SOURCE). With it, the citation is legitimate and the reference becomes a source.
    So the actions' own excerpts come first, and the search fills what is left of the budget: the excerpts sent to the
    LLM stay bounded (MAX_EXCERPTS), however many actions there are.
    A reference the knowledge index does not hold (SOC-CMM, say) is not added: the model is not to cite it.
    """
    wanted = [a["reference"] for a in actions if isinstance(a.get("reference"), str)]
    own = knowledge.excerpts(wanted)[:budget]
    taken = {h.reference for h in own}
    return (own + [h for h in hits if h.reference not in taken])[:budget]


class DraftRequest(BaseModel):
    # Unknown fields are ignored, not rejected: a newer core may add optional fields
    # (e.g. a correlation id) before this service is updated. They never reach the LLM.
    model_config = ConfigDict(extra="ignore")

    task: str
    context: dict[str, Any]

    @field_validator("context")
    @classmethod
    def _not_too_deep(cls, value: dict[str, Any]) -> dict[str, Any]:
        if nesting_depth(value) > MAX_CONTEXT_DEPTH:
            raise ValueError(f"context is nested more than {MAX_CONTEXT_DEPTH} levels")
        return value


# ADR 0017: how a question cites a section of the organization's own data (context.untrusted.organization).
ORGANIZATION_PREFIX = "org:"
_ORGANIZATION_ID = re.compile(r"^org:[a-z][a-z0-9-]*$")


class OrganizationSource(BaseModel):
    """A section of the organization's data the answer cites (contract OrganizationSource)."""

    model_config = ConfigDict(extra="forbid")

    kind: Literal["organization"] = "organization"
    id: str
    label: str


def organization_sections(context: dict[str, Any]) -> dict[str, str]:
    """The sections of ``context.untrusted.organization``, id -> label, in request order: only well-formed ids."""
    untrusted = context.get("untrusted")
    sections = untrusted.get("organization") if isinstance(untrusted, dict) else None
    if not isinstance(sections, list):
        return {}
    found: dict[str, str] = {}
    for section in sections:
        if isinstance(section, dict) and isinstance(section.get("id"), str) and _ORGANIZATION_ID.match(section["id"]):
            label = section.get("label")
            found[section["id"]] = label if isinstance(label, str) else section["id"]
    return found


def cited_organization_sources(text: str, sections: dict[str, str]) -> list[OrganizationSource]:
    """The sections the text cites as ``[org:<id>]``, in request order. An id the request did not send is never one."""
    cited = _citations(text)
    return [OrganizationSource(id=i, label=label) for i, label in sections.items() if _normalise(i).strip() in cited]


_LOGGABLE_SECTION_ID = re.compile(r"org:[a-z][a-z0-9-]{0,39}")


def invented_organization_ids(text: str, sections: dict[str, str]) -> list[str]:
    """The ``[org:...]`` citations that name a section the request did not send: the core refuses those drafts."""
    known = {_normalise(i).strip() for i in sections}
    return sorted(c for c in _citations(text) | _link_texts(text) if c.startswith(ORGANIZATION_PREFIX) and c not in known)


def invented_organization_citations(text: str, sections: dict[str, str]) -> int:
    return len(invented_organization_ids(text, sections))


class ProposedAction(BaseModel):
    """An operation the assistant proposes for the person to confirm (contract AiDraft.proposedActions). Never executed here."""

    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True, extra="forbid")

    action_id: str = Field(pattern=r"^[a-z][a-z0-9-]*$", max_length=64)
    params: dict[str, Any]


class Handoff(BaseModel):
    """A consultant should take over (contract AiDraft.handoff): from deterministic signals, never the model's confidence."""

    model_config = ConfigDict(extra="forbid")

    suggested: bool
    reason: Literal["low_confidence", "sensitive_topic", "out_of_scope", "requested"]


AnswerKind = Literal["legal", "organization", "guidance", "conversation"]


class AiDraft(BaseModel):
    """Mirrors pt.alinha.core.aigateway.AiDraft (AI Act labelling, RNF14 provenance)."""

    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True, extra="forbid")

    text: str
    model: str
    prompt_version: str
    sources: list[str]
    generated_at: datetime
    ai_generated: Literal[True] = True
    requires_human_review: Literal[True] = True
    # Only for tasks with a structured answer; left out of the JSON otherwise (response_model_exclude_none).
    items: list[DraftItem] | None = None
    # Set when the excerpts did not cover a legal question: `text` is the platform's canned answer.
    not_answered: bool = False
    # ADR 0017: the organization sections the text cites; left out of the JSON when there are none.
    organization_sources: list[OrganizationSource] | None = None
    # Question task only (RF21 as amended): what kind of answer this is, derived from what it cites, never chosen by the
    # model. Left out when the question was not answered.
    answer_kind: AnswerKind | None = None
    # Question task only: operations proposed for the person to confirm, at most MAX_PROPOSED_ACTIONS; left out when none.
    proposed_actions: list[ProposedAction] | None = Field(default=None, max_length=MAX_PROPOSED_ACTIONS)
    # Question task only: a consultant should take over; left out when no signal applies.
    handoff: Handoff | None = None
    # Risk-scenario task only: the structured proposal (scenario, impact range, mitigation and its cost); left out otherwise.
    risk_scenario: RiskScenario | None = None
    # What the model call cost (a /v1/drafts response only); left out when the provider reports none.
    usage: UsageReport | None = None


# question.v12 may answer with one short clarifying question (rule J); older prompts never do, so they keep their kinds.
CLARIFYING_PROMPT_VERSIONS = frozenset({"question.v12", "question.v13", "question.v14", "question.v15"})
MAX_CLARIFYING_QUESTION_CHARS = 300


def is_clarifying_question(text: str) -> bool:
    """One short line that is a single question: what rule J of question.v12 asks for when the data does not say enough."""
    stripped = text.strip()
    return (
        0 < len(stripped) <= MAX_CLARIFYING_QUESTION_CHARS
        and stripped.endswith("?")
        and stripped.count("?") == 1
        and "\n" not in stripped
    )


def answer_kind_of(
    question: str, sources: list[str], organization: list[OrganizationSource], *, clarifying: bool = False
) -> AnswerKind:
    """`legal` when the text cites legislation, `organization` when only the organization's data, else `guidance`.

    A text that cites nothing is a `conversation` when the question is chit-chat (a greeting, thanks, "explica melhor"),
    and `guidance` otherwise. The text made no legal claim: an uncited one is `notAnswered`, decided before.
    """
    if sources:
        return "legal"
    if organization:
        return "organization"
    return "conversation" if clarifying or is_chitchat(question) else "guidance"


def prepare_excerpts(task: str, context: dict[str, Any], hits: list[Hit], knowledge: KnowledgeBase, budget: int) -> list[Hit]:
    """What the question and policy tasks send: the search hits, each as its whole article (the question task puts the
    articles the question names first).

    The reference of every excerpt stays the one of the index, so what the model may cite (and the score used for the
    handoff) are unaffected. No-op for the other tasks.
    """
    if task == POLICY_TASK:
        return [knowledge.expand(h) for h in hits[:budget]]
    if task != QUESTION_TASK:
        return hits
    named = knowledge.articles(article_numbers(question_text(context)))
    seen = {h.reference for h in named}
    merged = (named + [h for h in hits if h.reference not in seen])[:budget]
    return [knowledge.expand(h) for h in merged]


async def search_excerpts(
    task: str, context: dict[str, Any], actions: list[dict[str, Any]], knowledge: KnowledgeBase, settings: Settings
) -> list[Hit]:
    """The excerpts sent to the model for ``context``. Deterministic: the same request gets the same excerpts."""
    is_question = task == QUESTION_TASK
    is_policy = task == POLICY_TASK
    # A policy searches by its title and legislation only: the client's answers are not about the law.
    queries = policy_queries(context) if is_policy else build_queries(context)
    # No text in the context means nothing to search for: no excerpts, and no sources invented.
    # The model runs on the CPU for a while: in a worker thread, so the event loop (and /health) keeps serving.
    budget = excerpt_budget(len(queries), settings.knowledge_top_k, QUESTION_MIN_EXCERPTS if is_question or is_policy else 0)
    hits = (
        await run_in_threadpool(knowledge.search_many, queries, budget, settings.knowledge_min_score)
        if queries
        else []
    )

    # A structured task's actions name their own legal references: their excerpts come first, within the same budget
    # (no-op for a free-text task).
    hits = with_action_references(hits, actions, knowledge, budget)
    return prepare_excerpts(task, context, hits, knowledge, budget)


def user_message(context: dict[str, Any], hits: list[Hit]) -> str:
    """The context and the excerpts go only here, as data; the instructions stay in `system`."""
    return json.dumps(
        {
            "context": context,
            "legislation": [{"reference": h.reference, "text": h.text} for h in hits],
        },
        ensure_ascii=False,
        sort_keys=True,
    )


def _checked_citations(
    cited_text: str, hits: list[Hit], sections: dict[str, str]
) -> tuple[list[str], list[OrganizationSource], bool]:
    """The sources and organization sections ``cited_text`` cites, and whether it also cites one nothing supports."""
    sources = cited_references(cited_text, hits)
    invented = invented_citations(cited_text, sources)
    if invented:
        # Only the count: the text may echo the client's context. The core refuses this draft.
        log.warning("draft cites %d reference(s) outside its excerpts", invented)
    organization = cited_organization_sources(cited_text, sections)
    invented_ids = invented_organization_ids(cited_text, sections)
    invented_organization = len(invented_ids)
    if invented_organization:
        # The text is model output and may echo the client's context: only an id shaped like the platform's own
        # section names (org:assets) is named, the rest is not.
        named = ", ".join(i if _LOGGABLE_SECTION_ID.fullmatch(i) else "<malformed>" for i in invented_ids)
        log.warning("draft cites %d organization section(s) the request did not send: %s", invented_organization, named)
    # A bracket shaped like a reference, or an [org:...] the request did not send, is a claim no excerpt supports.
    return sources, organization, bool(invented or invented_organization)


def finalize_question(
    context: dict[str, Any],
    prompt_version: str,
    model: str,
    answer: str,
    hits: list[Hit],
    settings: Settings,
) -> AiDraft:
    """The draft of a question from the model's ``answer``: tags out, citations checked, kind, proposals and handoff.

    The organization sections the answer may cite are the ones in ``context``.
    """
    return finalize_question_with_reason(context, prompt_version, model, answer, hits, settings)[0]


# A last paragraph the model adds to correct its own answer: "Nota: onde o texto acima cita ID.AR-5, deve ler-se ID.AR-6".
# Only a final paragraph that opens with "Nota" and a colon (optionally in bold or italics) is removed.
_TRAILING_NOTE = re.compile(r"(?:\n[ \t]*){2,}[*_(\[ \t]*Nota[*_ \t]*:.*\Z", re.DOTALL | re.IGNORECASE)


def strip_self_correction(text: str) -> str:
    """``text`` without a trailing paragraph where the model corrects its own answer ("Nota: ... deve ler-se ...")."""
    return _TRAILING_NOTE.sub("", text).rstrip()


def finalize_question_with_reason(
    context: dict[str, Any],
    prompt_version: str,
    model: str,
    answer: str,
    hits: list[Hit],
    settings: Settings,
) -> tuple[AiDraft, str | None]:
    """finalize_question and the rule that refused the answer (one of the REJECTED_* names), None when it stands."""
    # The assistant's tags are not part of the answer: out before the citation checks and before the text is returned.
    parsed = parse_answer(answer)
    parsed = replace(parsed, text=strip_self_correction(parsed.text))
    sources, organization, unsupported = _checked_citations(parsed.text, hits, organization_sections(context))
    return _question_draft(
        context, prompt_version, model, parsed, parsed.text, sources, organization, hits, settings, unsupported
    )


@router.post("/drafts", response_model=AiDraft, response_model_exclude_none=True)
async def create_draft(
    body: DraftRequest,
    provider: LlmProvider = Depends(get_provider),
    knowledge: KnowledgeBase = Depends(get_knowledge),
) -> AiDraft:
    template = get_template(body.task)
    if template is None:
        raise UnknownTask()
    # Checked before the search and the model: a structured task without actions has nothing to answer about.
    actions = actions_of(body.context) if template.output == "items" else []
    # A question's history, organization data and assistant catalogue within the contract's limits, or 422 before any
    # tokens are spent.
    is_question = body.task == QUESTION_TASK
    if is_question:
        check_question_context(body.context)

    is_policy = body.task == POLICY_TASK
    if is_policy:
        check_policy_context(body.context)

    if template.output == "scenario":
        return await _risk_scenario_draft(body.context, template, provider)

    settings = get_settings()
    hits = await search_excerpts(body.task, body.context, actions, knowledge, settings)

    user = user_message(body.context, hits)
    structured = template.output == "items"
    meter = UsageMeter()
    result = await provider.complete(system=template.system, user=user, json_output=structured)
    meter.add(result.usage)
    meter.log(endpoint="draft", model=result.model, tools=0)
    usage = meter.report() if result.usage is not None else None
    if is_question:
        draft = finalize_question(body.context, template.version, result.model, result.text, hits, settings)
        return draft.model_copy(update={"usage": usage})

    items = None
    text = result.text
    cited_text = result.text
    if structured:
        items = parse_items(
            result.text, actions, ranked=template.ranked, cite=lambda t: cited_references(t, hits)
        )
        text = render_text(items, actions, ranked=template.ranked)
        # Only what the model wrote counts: the rendered text also holds the caller's action titles, and a bracketed
        # reference in a title must not become a source the model never cited (RNF14).
        cited_text = "\n".join(i.rationale for i in items)

    sources, organization, _ = _checked_citations(cited_text, hits, {})
    return AiDraft(
        text=text,
        model=result.model,
        prompt_version=template.version,
        sources=sources,
        generated_at=datetime.now(UTC),
        items=items,
        organization_sources=organization or None,
        usage=usage,
    )


async def _risk_scenario_draft(context: dict[str, Any], template: PromptTemplate, provider: LlmProvider) -> AiDraft:
    """A scenario for one risk: no legislation search (it reads the risk's own data), no sources, nothing cited."""
    check_risk_scenario_context(context)
    meter = UsageMeter()
    result = await provider.complete(system=template.system, user=user_message(context, []), json_output=True)
    meter.add(result.usage)
    meter.log(endpoint="draft", model=result.model, tools=0)
    scenario = parse_risk_scenario(result.text)
    return AiDraft(
        text=render_risk_scenario_text(scenario),
        model=result.model,
        prompt_version=template.version,
        sources=[],
        generated_at=datetime.now(UTC),
        risk_scenario=scenario,
        usage=meter.report() if result.usage is not None else None,
    )


def _copies_the_example(text: str, context: dict[str, Any]) -> bool:
    """Whether text gives back a placeholder of the prompt's example that nothing the request sent holds."""
    return EXAMPLE_PLACEHOLDER in text and EXAMPLE_PLACEHOLDER not in str(context.get("untrusted"))


# Why a question's answer was replaced by the "not answered" text. Only the last one is the model's to fix by citing.
REJECTED_EMPTY = "empty"
REJECTED_EXAMPLE = "example_placeholder"
REJECTED_INVENTED_CITATION = "invented_citation"
REJECTED_UNCITED_LEGAL_CLAIM = "uncited_legal_claim"


def _rejection(text: str, context: dict[str, Any], sources: list[str], unsupported: bool) -> str | None:
    """The first rule that refuses ``text`` as an answer, or None. Same order of precedence as the checks always had."""
    if not text:
        return REJECTED_EMPTY
    if _copies_the_example(text, context):
        return REJECTED_EXAMPLE
    if sources:
        return None
    if unsupported:
        return REJECTED_INVENTED_CITATION
    return REJECTED_UNCITED_LEGAL_CLAIM if makes_uncited_legal_claim(text) else None


def _question_draft(
    context, prompt_version, model, parsed, text, sources, organization, hits, settings, unsupported
) -> tuple[AiDraft, str | None]:
    """The question task's draft: the answer, its kind, the proposed operations and the handoff signal."""
    question = question_text(context)
    asked_for_a_person = parsed.handoff_requested or asks_for_a_person(question)
    if not text and asked_for_a_person:
        text = HANDOFF_TEXT  # the model wrote only the tag: the platform says it
    # A thank-you or a greeting has no excerpts, so a light model may answer it with the "not answered" line.
    if is_courtesy(question) and (not text or text.startswith(NOT_ANSWERED_TEXT)):
        text = COURTESY_TEXT
    # Not answered: nothing at all, a placeholder of the prompt's example (even beside a real source: only this service
    # can tell), or, with no excerpt cited, a legal claim or a citation no excerpt supports (the text is then the platform's,
    # not a guess). A made-up citation beside a real source is the core's to refuse (CITATION_NOT_A_SOURCE, audited), and an
    # uncited legal sentence beside a cited one is judged on no sentence: a good answer often cites once and elaborates in the
    # next. Text that cites nothing and claims nothing about the law is guidance or conversation, and is kept (RF21 as amended).
    rejected = _rejection(text, context, sources, unsupported)
    not_answered = rejected is not None
    proposed = validate_proposals(parsed.proposals, catalogue_of(context))
    # A card is safe to show (the person confirms it): only the model's text is replaced.
    if not_answered and proposed:
        text, sources, organization, not_answered = REFUSED_WITH_CARD_TEXT if text else CARD_TEXT, [], [], False
        rejected = None
    if rejected:
        # Which rule only: the text may echo the client's data.
        log.warning("question answer refused by rule %s", rejected)
    clarifying = prompt_version in CLARIFYING_PROMPT_VERSIONS and is_clarifying_question(text)
    kind = None if not_answered else answer_kind_of(question, sources, organization, clarifying=clarifying)
    cited_scores = [h.score for h in hits if h.reference in sources]
    reason = handoff_reason(
        question=question,
        model_asked=parsed.handoff_requested,
        answer_kind=kind,
        best_cited_score=max(cited_scores, default=None),
        low_score=settings.knowledge_low_score,
        not_answered=not_answered,
        suggestions=can_handoff(context),
        announced=parsed.handoff_announced,
    )
    draft = AiDraft(
        text=NOT_ANSWERED_TEXT if not_answered else text,
        model=model,
        prompt_version=prompt_version,
        sources=[] if not_answered else sources,
        generated_at=datetime.now(UTC),
        not_answered=not_answered,
        organization_sources=None if not_answered else organization or None,
        answer_kind=kind,
        proposed_actions=[ProposedAction(action_id=p["actionId"], params=p["params"]) for p in proposed] or None,
        handoff=Handoff(suggested=True, reason=reason) if reason else None,
    )
    return draft, rejected
