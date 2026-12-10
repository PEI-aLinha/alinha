"""GET /v1/excerpts (contracts/ai/ai-service.v1.yaml): the text of one knowledge-base reference.

Public legislation text only, read from the loaded index: no LLM call and no client data. The core uses it to show the
text behind a source (AiDraft.sources carries the same references).
"""

from fastapi import APIRouter, Depends, HTTPException, Query
from pydantic import BaseModel

from ai_service.auth import require_service_token
from ai_service.deps import get_knowledge
from ai_service.knowledge.index import KnowledgeBase

router = APIRouter(prefix="/v1", dependencies=[Depends(require_service_token)])

# The whole article, bounded: a long article is cut at a chunk boundary (KnowledgeBase.expand).
MAX_EXCERPT_CHARS = 4000


class Excerpt(BaseModel):
    reference: str
    text: str


@router.get("/excerpts", response_model=Excerpt)
async def get_excerpt(
    reference: str = Query(max_length=200), knowledge: KnowledgeBase = Depends(get_knowledge)
) -> Excerpt:
    found = knowledge.excerpts([reference])
    if not found:
        raise HTTPException(status_code=404)
    hit = knowledge.expand(found[0], MAX_EXCERPT_CHARS)
    return Excerpt(reference=hit.reference, text=hit.text[:MAX_EXCERPT_CHARS])
