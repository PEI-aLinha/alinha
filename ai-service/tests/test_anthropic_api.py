import json

import httpx2
import pytest
from pydantic import SecretStr, ValidationError

from ai_service.config import ANTHROPIC_DEFAULT_BASE_URL, ANTHROPIC_DEFAULT_MODEL, Settings
from ai_service.providers import build_provider
from ai_service.providers.anthropic_api import JSON_INSTRUCTION, AnthropicApiProvider
from ai_service.providers.base import ProviderError, ProviderTimeout, ProviderTruncated

MODEL = "claude-opus-5-5"


def message(text="Rascunho.", stop_reason="end_turn", model=MODEL, extra_blocks=()):
    return {
        "id": "msg_test",
        "type": "message",
        "role": "assistant",
        "model": model,
        "content": [*extra_blocks, {"type": "text", "text": text}],
        "stop_reason": stop_reason,
        "stop_sequence": None,
        "usage": {"input_tokens": 10, "output_tokens": 5},
    }


def provider_answering(handler, **overrides):
    """A provider whose HTTP calls go to ``handler`` instead of the network."""
    client = httpx2.AsyncClient(transport=httpx2.MockTransport(handler))
    values = {
        "base_url": ANTHROPIC_DEFAULT_BASE_URL,
        "model": MODEL,
        "api_key": SecretStr("sk-ant-test"),
        "timeout_seconds": 1.0,
        "max_output_tokens": 100,
        "http_client": client,
    } | overrides
    return AnthropicApiProvider(**values)


def answer(status=200, body=None):
    def handler(request):
        handler.requests.append(request)
        return httpx2.Response(status, json=body if body is not None else message())

    handler.requests = []
    return handler


async def test_sends_a_messages_request_and_returns_the_text():
    handler = answer()
    provider = provider_answering(handler)

    result = await provider.complete(system="SYS", user='{"gaps": []}')

    assert result.text == "Rascunho."
    assert result.model == MODEL
    request = handler.requests[0]
    assert request.url.path == "/v1/messages"
    assert request.headers["authorization"] == "Bearer sk-ant-test"
    body = json.loads(request.content)
    assert body["system"] == "SYS"
    assert body["messages"] == [{"role": "user", "content": '{"gaps": []}'}]
    assert body["max_tokens"] == 100
    await provider.aclose()


async def test_json_output_asks_for_json_in_the_system_prompt():
    handler = answer()
    provider = provider_answering(handler)

    await provider.complete(system="SYS", user="{}", json_output=True)

    assert json.loads(handler.requests[0].content)["system"] == "SYS" + JSON_INSTRUCTION
    await provider.aclose()


async def test_thinking_blocks_are_not_part_of_the_answer():
    thinking = {"type": "thinking", "thinking": "", "signature": "sig"}
    provider = provider_answering(answer(body=message(extra_blocks=(thinking,))))

    assert (await provider.complete(system="S", user="U")).text == "Rascunho."
    await provider.aclose()


@pytest.mark.parametrize(
    ("body", "error"),
    [
        (message(stop_reason="max_tokens"), ProviderTruncated),
        (message(stop_reason="refusal"), ProviderError),
        (message(text="   "), ProviderError),
        (message(text="x" * 801), ProviderError),  # over max_output_tokens * 8 characters
    ],
)
async def test_unusable_answers_raise(body, error):
    provider = provider_answering(answer(body=body))

    with pytest.raises(error):
        await provider.complete(system="S", user="U")
    await provider.aclose()


@pytest.mark.parametrize("status", [400, 401, 429, 500, 529])
async def test_http_errors_become_provider_errors_without_retries(status):
    handler = answer(status=status, body={"type": "error", "error": {"type": "x", "message": "m"}})
    provider = provider_answering(handler)

    with pytest.raises(ProviderError, match=str(status)):
        await provider.complete(system="S", user="U")
    assert len(handler.requests) == 1  # the AI Gateway owns retries
    await provider.aclose()


async def test_timeout_becomes_provider_timeout():
    def handler(request):
        raise httpx2.ReadTimeout("slow", request=request)

    provider = provider_answering(handler)

    with pytest.raises(ProviderTimeout):
        await provider.complete(system="S", user="U")
    await provider.aclose()


async def test_connection_error_becomes_provider_error():
    def handler(request):
        raise httpx2.ConnectError("down", request=request)

    provider = provider_answering(handler)

    with pytest.raises(ProviderError, match="request failed"):
        await provider.complete(system="S", user="U")
    await provider.aclose()


def anthropic_settings(**overrides):
    values = {
        "llm_provider": "anthropic",
        "llm_model": MODEL,
        "allow_non_eu_llm": True,
        "bao_token": SecretStr("t"),
    } | overrides
    return Settings(**values)


def test_anthropic_needs_the_dev_opt_in():
    with pytest.raises(ValidationError, match="ALLOW_NON_EU_LLM=true"):
        anthropic_settings(allow_non_eu_llm=False)


def test_dev_opt_in_is_off_by_default(monkeypatch):
    monkeypatch.delenv("ALLOW_NON_EU_LLM", raising=False)

    with pytest.raises(ValidationError, match="ALLOW_NON_EU_LLM=true"):
        Settings(llm_provider="anthropic", llm_model=MODEL, bao_token=SecretStr("t"))


def test_anthropic_defaults_to_the_anthropic_api():
    settings = anthropic_settings()

    assert settings.llm_base_url is None
    assert settings.effective_llm_base_url == ANTHROPIC_DEFAULT_BASE_URL


def test_anthropic_defaults_to_sonnet():
    settings = anthropic_settings(llm_model=None)

    assert settings.effective_llm_model == ANTHROPIC_DEFAULT_MODEL == "claude-sonnet-5-5"


def test_llm_model_overrides_the_default():
    assert anthropic_settings(llm_model="claude-opus-5-5").effective_llm_model == "claude-opus-5-5"


@pytest.mark.parametrize(
    "url",
    [
        "https://api.mistral.ai/v1",  # anthropic speaks only to NON_EU_LLM_HOSTS
        "http://api.anthropic.com",
        "https://api.anthropic.com:8443",
        "https://user:pw@api.anthropic.com",
        "http://localhost:8080",
    ],
)
def test_anthropic_rejects_other_urls(url):
    with pytest.raises(ValidationError):
        anthropic_settings(llm_base_url=url, allow_local_llm=True)


def test_dev_opt_in_does_not_open_anthropic_to_openai_compat():
    with pytest.raises(ValidationError, match="EU_LLM_HOSTS"):
        Settings(
            llm_provider="openai_compat",
            llm_base_url="https://api.anthropic.com/v1",
            llm_model=MODEL,
            allow_non_eu_llm=True,
            bao_token=SecretStr("t"),
        )


def test_build_provider_builds_the_anthropic_adapter(monkeypatch):
    monkeypatch.setattr(
        "ai_service.secrets.read_llm_api_key", lambda settings: SecretStr("sk-ant-test")
    )

    provider = build_provider(anthropic_settings())

    assert isinstance(provider, AnthropicApiProvider)
