"""POST /v1/drafts (contracts/ai/ai-service.v1.yaml).

The service only drafts: it returns text with provenance and never writes
platform data (RNF11). The context arrives already redacted by the core (RNF13).
Each draft is grounded on excerpts of the reference legislation, searched in the
read-only knowledge base; their references are returned in `sources` (RNF14).
"""

import json
from datetime import UTC, datetime
from typing import Any, Literal

from fastapi import APIRouter, Depends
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

# The search query is built from the context's text; past this length it adds cost and little meaning.
MAX_QUERY_CHARS = 2000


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


def build_query(context: dict[str, Any]) -> str:
    """The strings in the context, in key order, joined by spaces: what to search the legislation for.

    Iterative like _depth. Numbers, booleans and keys are left out: they carry no meaning for the search.
    """
    parts: list[str] = []
    stack: list[Any] = [context]
    while stack:
        current = stack.pop()
        if isinstance(current, str):
            if current.strip():
                parts.append(current.strip())
        elif isinstance(current, dict):
            stack.extend(current[key] for key in sorted(current, reverse=True))
        elif isinstance(current, list):
            stack.extend(reversed(current))
    return " ".join(parts)[:MAX_QUERY_CHARS]


def _unique_references(hits: list[Hit]) -> list[str]:
    """References in score order, each once (several excerpts can come from the same article)."""
    return list(dict.fromkeys(h.reference for h in hits))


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
    query = build_query(body.context)
    # No text in the context means nothing to search for: no excerpts, and no sources invented.
    hits = knowledge.search(query, settings.knowledge_top_k, settings.knowledge_min_score) if query else []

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

    return AiDraft(
        text=result.text,
        model=result.model,
        prompt_version=template.version,
        sources=_unique_references(hits),
        generated_at=datetime.now(UTC),
    )
