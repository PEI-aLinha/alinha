"""FastAPI dependencies shared by the routes."""

from fastapi import Request

from ai_service.knowledge.index import KnowledgeBase
from ai_service.providers.base import LlmProvider


def get_provider(request: Request) -> LlmProvider:
    """The LLM provider built at startup (see main.create_app)."""
    return request.app.state.provider


def get_knowledge(request: Request) -> KnowledgeBase:
    """The legislation knowledge base loaded at startup (see main.create_app)."""
    return request.app.state.knowledge
