from ai_service.config import Settings
from ai_service.providers.base import LlmProvider


def build_provider(settings: Settings) -> LlmProvider:
    if settings.llm_provider == "fake":
        from ai_service.providers.fake import FakeProvider
        return FakeProvider(delay_seconds=settings.fake_llm_delay_ms / 1000)

    if settings.llm_provider in ("anthropic_vertex", "gemini_vertex"):
        return _build_vertex(settings)

    from ai_service.secrets import read_llm_api_key

    if settings.llm_provider == "anthropic":
        from ai_service.providers.anthropic_api import AnthropicApiProvider
        return AnthropicApiProvider(
            base_url=settings.effective_llm_base_url,
            model=settings.effective_llm_model,
            api_key=read_llm_api_key(settings),
            timeout_seconds=settings.llm_timeout_seconds,
            max_output_tokens=settings.llm_max_output_tokens,
            prompt_cache=settings.llm_prompt_cache,
        )

    from ai_service.providers.openai_compat import OpenAiCompatProvider

    # Guaranteed by Settings' validator; the assert only narrows the types for mypy.
    assert settings.llm_base_url and settings.llm_model
    return OpenAiCompatProvider(
        base_url=settings.llm_base_url,
        model=settings.llm_model,
        api_key=read_llm_api_key(settings),
        timeout_seconds=settings.llm_timeout_seconds,
        max_output_tokens=settings.llm_max_output_tokens,
    )


def _build_vertex(settings: Settings) -> LlmProvider:
    from ai_service.providers.vertex import service_account_credentials
    from ai_service.secrets import read_gcp_service_account

    # Guaranteed by Settings' validator (EU region included); the assert only narrows the types for mypy.
    assert settings.llm_model and settings.llm_gcp_project and settings.llm_region
    credentials = service_account_credentials(read_gcp_service_account(settings))
    common = {
        "project": settings.llm_gcp_project,
        "region": settings.llm_region,
        "model": settings.llm_model,
        "credentials": credentials,
        "timeout_seconds": settings.llm_timeout_seconds,
        "max_output_tokens": settings.llm_max_output_tokens,
    }
    if settings.llm_provider == "anthropic_vertex":
        from ai_service.providers.anthropic_vertex import AnthropicVertexProvider
        return AnthropicVertexProvider(**common, prompt_cache=settings.llm_prompt_cache)

    from ai_service.providers.gemini_vertex import GeminiVertexProvider
    return GeminiVertexProvider(**common)
