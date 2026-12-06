"""POST /v1/drafts (contracts/ai/ai-service.v1.yaml).

The service only drafts: it returns text with provenance and never writes
platform data (RNF11). The context arrives already redacted by the core (RNF13).
Each draft is grounded on excerpts of the reference legislation, searched in the
read-only knowledge base. `sources` lists the references of the excerpts the draft
cites (RNF14), not every excerpt it was given.
"""

import json
import re
from datetime import UTC, datetime
from typing import Any, Literal

from fastapi import APIRouter, Depends
from fastapi.concurrency import run_in_threadpool
from pydantic import BaseModel, ConfigDict, field_validator
from pydantic.alias_generators import to_camel

from ai_service.auth import require_service_token
from ai_service.config import get_settings
from ai_service.deps import get_knowledge, get_provider
from ai_service.errors import UnknownTask
from ai_service.knowledge.index import Hit, KnowledgeBase
from ai_service.prompts import get_template
from ai_service.providers.base import LlmProvider

router = APIRouter(prefix="/v1", dependencies=[Depends(require_service_token)])

# Real contexts are a few levels deep (organization -> controls -> answers). Deeper nesting is
# a bug or abuse, and very deep values are costly to serialise for the LLM.
MAX_CONTEXT_DEPTH = 20

# The embedding model reads only its first 128 tokens (about 400 characters of Portuguese) and drops the rest, so a
# longer query would be cut anyway. Each gap gets its own query instead (build_queries).
MAX_QUERY_CHARS = 400
# Lists in the context whose items each get their own search query.
QUERY_LISTS = ("gaps", "controls")
# Bounds the embedding work of one request.
MAX_QUERIES = 64
# Excerpts sent to the LLM: at least KNOWLEDGE_TOP_K, and EXCERPTS_PER_QUERY for each gap, so a context with many gaps
# does not leave most of them without legislation; the per-gap share stops at MAX_EXCERPTS (about 3000 tokens).
EXCERPTS_PER_QUERY = 2
MAX_EXCERPTS = 24

# FR21: the platform's own answer when the reference legislation does not cover the question. Produced here, never by
# the model: a canned text a model could imitate is not a guarantee.
NOT_ANSWERED_TEXT = "Não tenho essa informação na legislação de referência da plataforma. Pergunte à equipa de consultoria."
# The only task whose empty answer becomes NOT_ANSWERED_TEXT: a roadmap without sources is still a roadmap draft.
QUESTION_TASK = "question"

# Ids, statuses, levels and answers say nothing about the legislation ("gap", "partial", "no", a UUID): left out.
_SKIPPED_KEY = re.compile(r"^(id|status|level|answer)$|_id$|[a-z]Id$", re.IGNORECASE)
_UUID = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", re.IGNORECASE)
_SPACES = re.compile(r"\s+")
_CITATION = re.compile(r"\[([^\[\]]+)\]")


def _depth(value: Any) -> int:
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

    Iterative like _depth. Numbers, booleans, keys, ids, statuses, levels and answers are left out: they carry no meaning for
    the search, and in a query cut at the model's limit they would push out the words that do.
    """
    parts: list[str] = []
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


def _question_first(context: dict[str, Any]) -> list[str]:
    """The free-form question as its own query.

    A question context also carries the page's title and the control's requirements, and those come first when the
    whole context is joined in key order: the question used to be cut at MAX_QUERY_CHARS on the longest pages, so the
    search never saw it. It is short, so it is searched on its own, ahead of everything else.
    """
    untrusted = context.get("untrusted")
    if not isinstance(untrusted, dict) or "question" not in untrusted:
        return []
    return [query_text(untrusted["question"])]


def build_queries(context: dict[str, Any]) -> list[str]:
    """What to search the legislation for: one query per item of the context's gaps (or controls).

    A context without those lists gives one query from all its text, and a free-form question always gets its own
    query first. Empty and repeated queries are dropped.
    """
    items = [item for key in QUERY_LISTS if isinstance(context.get(key), list) for item in context[key]]
    queries = [query_text(item) for item in items] if items else [query_text(context)]
    return list(dict.fromkeys(q for q in _question_first(context) + queries if q))[:MAX_QUERIES]


def excerpt_budget(queries: int, top_k: int) -> int:
    """How many excerpts to search for, given the number of queries and the configured minimum."""
    return max(top_k, min(MAX_EXCERPTS, EXCERPTS_PER_QUERY * queries))


def _normalise(text: str) -> str:
    return _SPACES.sub(" ", text).casefold()


def cited_references(text: str, hits: list[Hit]) -> list[str]:
    """References of the excerpts the draft cites, in hit order, each once.

    The prompt asks for the reference in brackets. A reference counts as cited only when a bracketed citation, or one
    of its ";"-separated parts ("[A; B]" cites A and B), equals it (case and spacing ignored). Equality, not a substring
    test: "art. 27.º" is a prefix of "art. 27.º, n.º 1" and must not count when only the longer one is cited.
    Nothing outside the excerpts can be returned.
    """
    cited = {_normalise(part).strip() for group in _CITATION.findall(text) for part in group.split(";")}
    return list(dict.fromkeys(h.reference for h in hits if _normalise(h.reference).strip() in cited))


class DraftRequest(BaseModel):
    # Unknown fields are ignored, not rejected: a newer core may add optional fields
    # (e.g. a correlation id) before this service is updated. They never reach the LLM.
    model_config = ConfigDict(extra="ignore")

    task: str
    context: dict[str, Any]

    @field_validator("context")
    @classmethod
    def _not_too_deep(cls, value: dict[str, Any]) -> dict[str, Any]:
        if _depth(value) > MAX_CONTEXT_DEPTH:
            raise ValueError(f"context is nested more than {MAX_CONTEXT_DEPTH} levels")
        return value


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
    not_answered: bool = False


@router.post("/drafts", response_model=AiDraft)
async def create_draft(
    body: DraftRequest,
    provider: LlmProvider = Depends(get_provider),
    knowledge: KnowledgeBase = Depends(get_knowledge),
) -> AiDraft:
    template = get_template(body.task)
    if template is None:
        raise UnknownTask()

    settings = get_settings()
    queries = build_queries(body.context)
    # No text in the context means nothing to search for: no excerpts, and no sources invented.
    # The model runs on the CPU for a while: in a worker thread, so the event loop (and /health) keeps serving.
    hits = (
        await run_in_threadpool(
            knowledge.search_many,
            queries,
            excerpt_budget(len(queries), settings.knowledge_top_k),
            settings.knowledge_min_score,
        )
        if queries
        else []
    )

    # The context and the excerpts go only in the user message, as data; the instructions stay in `system`.
    user = json.dumps(
        {
            "context": body.context,
            "legislation": [{"reference": h.reference, "text": h.text} for h in hits],
        },
        ensure_ascii=False,
        sort_keys=True,
    )
    result = await provider.complete(system=template.system, user=user)

    sources = cited_references(result.text, hits)
    # A question citing no excerpt was not answered by the reference legislation: the text is the platform's, not a guess.
    not_answered = body.task == QUESTION_TASK and not sources

    return AiDraft(
        text=NOT_ANSWERED_TEXT if not_answered else result.text,
        model=result.model,
        prompt_version=template.version,
        sources=sources,
        generated_at=datetime.now(UTC),
        not_answered=not_answered,
    )
