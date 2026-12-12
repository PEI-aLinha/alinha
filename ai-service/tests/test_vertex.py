import json
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock

import anthropic
import httpx
import pytest
from google.genai import errors as genai_errors
from pydantic import SecretStr

from ai_service.config import EU_LLM_REGIONS, Settings
from ai_service.providers import build_provider
from ai_service.providers.anthropic_api import JSON_INSTRUCTION
from ai_service.providers.anthropic_vertex import AnthropicVertexProvider
from ai_service.providers.base import ProviderError, ProviderTimeout, ProviderTruncated
from ai_service.providers.gemini_vertex import GeminiVertexProvider
from ai_service.providers.vertex import provenance_model, service_account_credentials

COMMON = {"project": "p", "region": "europe-west1", "model": "m", "credentials": object(), "timeout_seconds": 1.0}


def vertex(**overrides):
    values = {
        "llm_provider": "anthropic_vertex",
        "llm_model": "claude-opus-5-5",
        "llm_gcp_project": "proj",
        "llm_region": "europe-west1",
        "bao_token": SecretStr("t"),
    } | overrides
    return Settings(**values)


# -- configuration ------------------------------------------------------------------------------------------------


@pytest.mark.parametrize("provider", ["anthropic_vertex", "gemini_vertex"])
def test_vertex_providers_accept_an_eu_region(provider):
    assert vertex(llm_provider=provider).llm_region in EU_LLM_REGIONS


@pytest.mark.parametrize("region", ["global", "us-east5", "europe-west2", "EUROPE-WEST1"])
def test_vertex_rejects_a_region_outside_the_eu_allowlist(region):
    with pytest.raises(ValueError, match="EU_LLM_REGIONS"):
        vertex(llm_region=region)


@pytest.mark.parametrize("missing", ["llm_model", "llm_gcp_project", "llm_region"])
def test_vertex_requires_model_project_and_region(missing):
    with pytest.raises(ValueError, match=missing.upper()):
        vertex(**{missing: None})


def test_vertex_does_not_take_a_base_url():
    with pytest.raises(ValueError, match="LLM_BASE_URL"):
        vertex(llm_base_url="https://api.mistral.ai/v1")


# -- service account ------------------------------------------------------------------------------------------------


def test_a_malformed_service_account_is_refused_without_echoing_it():
    with pytest.raises(ProviderError) as exc:
        service_account_credentials(SecretStr("{not json LEAKME"))
    assert "LEAKME" not in str(exc.value)


def test_a_service_account_missing_its_key_is_refused():
    with pytest.raises(ProviderError):
        service_account_credentials(SecretStr(json.dumps({"type": "service_account"})))


def test_provenance_names_platform_region_and_model():
    assert provenance_model("europe-west1", "claude-opus-5-5") == "vertex/europe-west1/claude-opus-5-5"


# -- Claude on Vertex -------------------------------------------------------------------------------------------------


def claude(text="Rascunho.", stop_reason="end_turn", blocks=None):
    content = blocks if blocks is not None else [SimpleNamespace(type="text", text=text)]
    return SimpleNamespace(content=content, stop_reason=stop_reason)


def claude_provider(answer=None, error=None, **over):
    client = MagicMock()
    client.messages.create = AsyncMock(return_value=answer, side_effect=error)
    client.close = AsyncMock()
    return AnthropicVertexProvider(**COMMON, client=client, **over), client


async def test_claude_sends_no_temperature_and_a_bounded_output():
    provider, client = claude_provider(claude(), max_output_tokens=16000)

    result = await provider.complete(system="SYS", user="CTX")

    kwargs = client.messages.create.call_args.kwargs
    assert kwargs["system"] == "SYS"
    assert kwargs["messages"] == [{"role": "user", "content": "CTX"}]
    assert kwargs["max_tokens"] == 16000
    assert "temperature" not in kwargs
    assert result.text == "Rascunho."
    assert result.model == "vertex/europe-west1/m"


async def test_claude_asks_for_json_in_the_system_prompt_when_the_task_is_structured():
    provider, client = claude_provider(claude(text="{}"))

    await provider.complete(system="SYS", user="CTX", json_output=True)

    assert client.messages.create.call_args.kwargs["system"] == "SYS" + JSON_INSTRUCTION


async def test_claude_joins_the_text_blocks_and_ignores_the_others():
    blocks = [SimpleNamespace(type="text", text="A"), SimpleNamespace(type="thinking"), SimpleNamespace(type="text", text="B")]
    provider, _ = claude_provider(claude(blocks=blocks))
    assert (await provider.complete(system="s", user="u")).text == "AB"


async def test_claude_refusal_is_a_provider_error():
    provider, _ = claude_provider(claude(stop_reason="refusal"))
    with pytest.raises(ProviderError, match="refused"):
        await provider.complete(system="s", user="u")


async def test_claude_cut_off_output_is_truncated_not_a_draft():
    provider, _ = claude_provider(claude(stop_reason="max_tokens"))
    with pytest.raises(ProviderTruncated):
        await provider.complete(system="s", user="u")


async def test_claude_empty_output_is_a_provider_error():
    provider, _ = claude_provider(claude(text="  "))
    with pytest.raises(ProviderError, match="empty"):
        await provider.complete(system="s", user="u")


async def test_claude_sdk_timeout_is_a_provider_timeout():
    provider, _ = claude_provider(error=anthropic.APITimeoutError(request=httpx.Request("POST", "https://x")))
    with pytest.raises(ProviderTimeout):
        await provider.complete(system="s", user="u")


async def test_claude_other_sdk_errors_are_provider_errors_without_details():
    error = anthropic.APIConnectionError(request=httpx.Request("POST", "https://x"))
    provider, _ = claude_provider(error=error)
    with pytest.raises(ProviderError) as exc:
        await provider.complete(system="s", user="u")
    assert not isinstance(exc.value, ProviderTimeout)


async def test_claude_aclose_closes_the_client():
    provider, client = claude_provider(claude())
    await provider.aclose()
    client.close.assert_awaited_once()


# -- Gemini on Vertex -------------------------------------------------------------------------------------------------


def gemini(text="Rascunho.", finish="STOP", candidates=True):
    candidate = SimpleNamespace(finish_reason=SimpleNamespace(name=finish))
    return SimpleNamespace(candidates=[candidate] if candidates else [], text=text)


def gemini_provider(answer=None, error=None, **over):
    client = MagicMock()
    client.aio.models.generate_content = AsyncMock(return_value=answer, side_effect=error)
    client.aio.aclose = AsyncMock()
    return GeminiVertexProvider(**COMMON, client=client, **over), client


async def test_gemini_asks_for_a_json_response_when_the_task_is_structured():
    provider, client = gemini_provider(gemini(text="{}"))

    await provider.complete(system="s", user="u", json_output=True)

    assert client.aio.models.generate_content.call_args.kwargs["config"].response_mime_type == "application/json"


async def test_gemini_sends_system_and_user_apart_and_records_provenance():
    provider, client = gemini_provider(gemini(), max_output_tokens=2000)

    result = await provider.complete(system="SYS", user="CTX")

    kwargs = client.aio.models.generate_content.call_args.kwargs
    assert kwargs["contents"] == "CTX"
    assert kwargs["config"].system_instruction == "SYS"
    assert kwargs["config"].max_output_tokens == 2000
    assert result.model == "vertex/europe-west1/m"


async def test_gemini_blocked_prompt_is_a_provider_error():
    provider, _ = gemini_provider(gemini(candidates=False))
    with pytest.raises(ProviderError, match="blocked"):
        await provider.complete(system="s", user="u")


async def test_gemini_safety_stop_is_a_provider_error():
    provider, _ = gemini_provider(gemini(finish="SAFETY"))
    with pytest.raises(ProviderError, match="safety"):
        await provider.complete(system="s", user="u")


async def test_gemini_cut_off_output_is_truncated():
    provider, _ = gemini_provider(gemini(finish="MAX_TOKENS"))
    with pytest.raises(ProviderTruncated):
        await provider.complete(system="s", user="u")


async def test_gemini_empty_text_is_a_provider_error():
    provider, _ = gemini_provider(gemini(text=None))
    with pytest.raises(ProviderError, match="empty"):
        await provider.complete(system="s", user="u")


async def test_gemini_gateway_timeout_is_a_provider_timeout():
    provider, _ = gemini_provider(error=genai_errors.APIError(504, {"error": {"message": "x"}}))
    with pytest.raises(ProviderTimeout):
        await provider.complete(system="s", user="u")


async def test_gemini_other_api_errors_are_provider_errors():
    provider, _ = gemini_provider(error=genai_errors.APIError(403, {"error": {"message": "x"}}))
    with pytest.raises(ProviderError, match="403"):
        await provider.complete(system="s", user="u")


async def test_gemini_unknown_errors_never_leak_a_library_error():
    provider, _ = gemini_provider(error=RuntimeError("boom"))
    with pytest.raises(ProviderError, match="RuntimeError"):
        await provider.complete(system="s", user="u")


async def test_gemini_aclose_closes_the_client():
    provider, client = gemini_provider(gemini())
    await provider.aclose()
    client.aio.aclose.assert_awaited_once()


# -- wiring ---------------------------------------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("name", "cls"), [("anthropic_vertex", AnthropicVertexProvider), ("gemini_vertex", GeminiVertexProvider)]
)
def test_build_provider_reads_the_service_account_from_openbao(monkeypatch, name, cls):
    seen = {}
    monkeypatch.setattr("ai_service.secrets.read_gcp_service_account", lambda s: SecretStr("{}"))
    monkeypatch.setattr(
        "ai_service.providers.vertex.service_account_credentials", lambda info: seen.setdefault("c", object())
    )

    provider = build_provider(vertex(llm_provider=name))

    assert isinstance(provider, cls)
    assert seen["c"] is not None


def test_the_service_account_is_read_from_the_configured_field(monkeypatch):
    seen = {}

    def fake_read(settings, field):
        seen["field"] = field
        return SecretStr("{}")

    monkeypatch.setattr("ai_service.secrets._read_field", fake_read)
    from ai_service.secrets import read_gcp_service_account

    read_gcp_service_account(vertex())
    assert seen["field"] == "gcp.service-account"
