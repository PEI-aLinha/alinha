"""Usage metrics and Anthropic prompt caching: request bodies as sent, usage as parsed, the log line and the contract."""

import json
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock

import httpx2
import pytest
from fakes import contract_validator
from fastapi.testclient import TestClient
from pydantic import SecretStr, ValidationError

from ai_service.config import ANTHROPIC_DEFAULT_BASE_URL, Settings
from ai_service.providers import build_provider
from ai_service.providers.anthropic_api import AnthropicApiProvider
from ai_service.providers.anthropic_tools import MIN_CACHEABLE_TOKENS_OTHER_MODELS, min_cacheable_tokens, usage_of
from ai_service.providers.anthropic_vertex import AnthropicVertexProvider
from ai_service.providers.base import StepResult, ToolCall, ToolSpec, Turn, Usage
from ai_service.providers.fake import FakeProvider
from ai_service.main import create_app

MODEL = "claude-sonnet-5-5"
CACHE = {"type": "ephemeral"}
# Big enough to be cached on a current model (512 tokens, estimated at 4 characters each), small ones are below it.
BIG = "x" * 4000
SPECS = [
    ToolSpec("list_assets", "Lists assets. " + BIG, {"type": "object", "properties": {}}),
    ToolSpec("list_risks", "Lists risks.", {"type": "object", "properties": {}}),
]
CALLS = (ToolCall("toolu_1", "list_assets", {}),)
FIRST = [Turn("user", '{"context": "' + BIG + '"}')]
SECOND = [
    *FIRST,
    Turn("assistant", "", tool_calls=CALLS),
    Turn("tool", '{"untrusted_tool_result": 1}', call_id="toolu_1"),
]
SYSTEM = "SYS " + BIG


def reply(usage=...):
    body = {
        "id": "msg_test",
        "type": "message",
        "role": "assistant",
        "model": MODEL,
        "content": [{"type": "text", "text": "Olá."}],
        "stop_reason": "end_turn",
        "stop_sequence": None,
        "usage": {"input_tokens": 10, "output_tokens": 5} if usage is ... else usage,
    }
    if usage is None:
        del body["usage"]
    return body


class Claude:
    def __init__(self, body=None, **options):
        self.bodies: list[dict] = []
        self.raw: list[bytes] = []

        def handler(request):
            self.raw.append(request.content)
            self.bodies.append(json.loads(request.content))
            return httpx2.Response(200, json=body or reply())

        self.provider = AnthropicApiProvider(
            base_url=ANTHROPIC_DEFAULT_BASE_URL,
            model=MODEL,
            api_key=SecretStr("sk-ant-test"),
            timeout_seconds=60,
            http_client=httpx2.AsyncClient(transport=httpx2.MockTransport(handler)),
            **options,
        )

    async def step(self, turns=FIRST, tools=SPECS, system=SYSTEM, **kwargs):
        return await self.provider.step(system=system, turns=list(turns), tools=list(tools), timeout=5, **kwargs)


def marked(value, path="$"):
    """The paths of every cache_control in a JSON value."""
    if isinstance(value, dict):
        here = [path] if "cache_control" in value else []
        return here + [p for k, v in value.items() for p in marked(v, f"{path}.{k}")]
    if isinstance(value, list):
        return [p for i, v in enumerate(value) for p in marked(v, f"{path}[{i}]")]
    return []


# -- configuration ---------------------------------------------------------------------------------------------------


def test_prompt_cache_is_on_by_default():
    assert Settings().llm_prompt_cache is True


@pytest.mark.parametrize("value, expected", [("true", True), ("false", False), ("0", False), ("1", True)])
def test_prompt_cache_reads_llm_prompt_cache(monkeypatch, value, expected):
    monkeypatch.setenv("LLM_PROMPT_CACHE", value)

    assert Settings().llm_prompt_cache is expected


def test_prompt_cache_refuses_a_value_that_is_not_a_boolean(monkeypatch):
    monkeypatch.setenv("LLM_PROMPT_CACHE", "maybe")

    with pytest.raises(ValidationError, match="llm_prompt_cache"):
        Settings()


@pytest.mark.parametrize("enabled", [True, False])
def test_the_setting_reaches_the_anthropic_adapter(monkeypatch, enabled):
    monkeypatch.setenv("LLM_PROVIDER", "anthropic")
    monkeypatch.setenv("ALLOW_NON_EU_LLM", "true")
    monkeypatch.setenv("LLM_PROMPT_CACHE", str(enabled).lower())
    monkeypatch.setattr("ai_service.secrets.read_llm_api_key", lambda settings: SecretStr("k"))

    provider = build_provider(Settings())

    assert provider._prompt_cache is enabled


# -- breakpoints -----------------------------------------------------------------------------------------------------


async def test_breakpoints_sit_on_the_last_tool_the_system_block_and_the_context_block():
    claude = Claude()

    await claude.step()

    [body] = claude.bodies
    assert sorted(marked(body)) == ["$.messages[0].content[0]", "$.system[0]", "$.tools[1]"]
    assert body["tools"][1]["cache_control"] == CACHE
    assert "cache_control" not in body["tools"][0]
    assert body["system"] == [{"type": "text", "text": SYSTEM, "cache_control": CACHE}]
    assert body["messages"] == [
        {"role": "user", "content": [{"type": "text", "text": FIRST[0].text, "cache_control": CACHE}]}
    ]


async def test_tool_results_and_later_turns_are_never_marked_and_there_are_at_most_four_breakpoints():
    claude = Claude()

    await claude.step(turns=SECOND)

    [body] = claude.bodies
    assert len(marked(body)) == 3
    assert marked(body["messages"][1:]) == []
    assert body["messages"][2]["content"][0]["type"] == "tool_result"


async def test_the_cached_prefix_is_byte_identical_between_two_steps_of_one_question():
    claude = Claude()

    await claude.step(turns=FIRST)
    await claude.step(turns=SECOND)
    await claude.step(turns=SECOND, answer_only=True)

    def prefix(body):
        return json.dumps([body["tools"], body["system"], body["messages"][0]], sort_keys=False, ensure_ascii=False)

    first, second, last = claude.bodies
    assert prefix(first) == prefix(second) == prefix(last)
    assert last["tool_choice"] == {"type": "none"}  # only tool_choice differs: it does not touch tools and system


async def test_a_prefix_too_small_to_cache_is_sent_without_markers():
    claude = Claude()
    tiny = [ToolSpec("t", "d", {"type": "object", "properties": {}})]

    await claude.step(turns=[Turn("user", "Q")], tools=tiny, system="SYS")

    [body] = claude.bodies
    assert marked(body) == []
    assert body["system"] == "SYS"
    assert body["messages"] == [{"role": "user", "content": "Q"}]


async def test_only_the_prefixes_that_are_big_enough_are_marked():
    claude = Claude()

    # Small tools and system, a big context: only the context block reaches the minimum.
    await claude.step(turns=FIRST, tools=[SPECS[1]], system="SYS")

    assert marked(claude.bodies[0]) == ["$.messages[0].content[0]"]


async def test_without_tools_the_system_and_context_are_still_marked():
    claude = Claude()

    await claude.step(tools=[])

    body = claude.bodies[0]
    assert "tools" not in body
    assert sorted(marked(body)) == ["$.messages[0].content[0]", "$.system[0]"]


async def test_a_disabled_cache_sends_no_cache_control_at_all():
    claude = Claude(prompt_cache=False)

    await claude.step()
    await claude.step(turns=SECOND)

    assert all(marked(body) == [] for body in claude.bodies)
    assert claude.bodies[0]["system"] == SYSTEM
    assert claude.bodies[0]["messages"] == [{"role": "user", "content": FIRST[0].text}]


def test_an_unknown_model_needs_the_largest_minimum():
    assert min_cacheable_tokens("claude-haiku-5-5") == 512
    assert min_cacheable_tokens("claude-haiku-4-5") == MIN_CACHEABLE_TOKENS_OTHER_MODELS


async def test_vertex_marks_the_same_places():
    client = MagicMock()
    answer = SimpleNamespace(
        content=[SimpleNamespace(type="text", text="Olá.")], stop_reason="end_turn", model="m", usage=None
    )
    client.messages.create = AsyncMock(return_value=answer)
    provider = AnthropicVertexProvider(
        project="p", region="europe-west1", model=MODEL, credentials=object(), timeout_seconds=60, client=client
    )

    await provider.step(system=SYSTEM, turns=FIRST, tools=SPECS, timeout=5)

    sent = client.messages.create.call_args.kwargs
    assert sorted(marked(sent)) == ["$.messages[0].content[0]", "$.system[0]", "$.tools[1]"]


async def test_vertex_with_the_cache_off_sends_no_markers():
    client = MagicMock()
    answer = SimpleNamespace(content=[SimpleNamespace(type="text", text="Olá.")], stop_reason="end_turn", model="m")
    client.messages.create = AsyncMock(return_value=answer)
    provider = AnthropicVertexProvider(
        project="p", region="europe-west1", model=MODEL, credentials=object(), timeout_seconds=60, client=client,
        prompt_cache=False,
    )

    result = await provider.step(system=SYSTEM, turns=FIRST, tools=SPECS, timeout=5)

    assert marked(client.messages.create.call_args.kwargs) == []
    assert result.usage is None  # no usage on the response is tolerated


# -- usage ------------------------------------------------------------------------------------------------------------


async def test_the_four_counters_are_parsed_from_the_response():
    usage = {
        "input_tokens": 12,
        "output_tokens": 34,
        "cache_creation_input_tokens": 5000,
        "cache_read_input_tokens": 700,
    }
    claude = Claude(reply(usage))

    step = await claude.step()
    done = await claude.provider.complete(system="S", user="U")

    expected = Usage(input_tokens=12, output_tokens=34, cache_read_tokens=700, cache_write_tokens=5000)
    assert step.usage == expected
    assert done.usage == expected


async def test_a_response_without_usage_is_tolerated():
    claude = Claude(reply(None))

    step = await claude.step()
    done = await claude.provider.complete(system="S", user="U")

    assert step.usage is None and done.usage is None


def test_null_and_bogus_counters_are_not_reported():
    raw = SimpleNamespace(
        usage=SimpleNamespace(input_tokens=3, output_tokens=None, cache_read_input_tokens="9", cache_creation_input_tokens=True)
    )

    assert usage_of(raw) == Usage(input_tokens=3)
    assert usage_of(SimpleNamespace(usage=SimpleNamespace())) is None


def test_usages_add_up_and_a_counter_nobody_reports_stays_unknown():
    total = Usage(input_tokens=1, cache_read_tokens=100).plus(Usage(input_tokens=2, output_tokens=7)).plus(None)

    assert total == Usage(input_tokens=3, output_tokens=7, cache_read_tokens=100, cache_write_tokens=None)


def test_the_cache_hit_ratio_is_the_share_of_the_prompt_read_from_the_cache():
    assert Usage(input_tokens=100, cache_read_tokens=700, cache_write_tokens=200).cache_hit_ratio == 0.7
    assert Usage(input_tokens=100, output_tokens=5).cache_hit_ratio == 0.0
    assert Usage(output_tokens=5).cache_hit_ratio is None
    assert Usage().cache_hit_ratio is None


async def test_openai_compatible_usage_takes_the_cached_tokens_out_of_the_input():
    from ai_service.providers.openai_compat import _usage

    body = {"usage": {"prompt_tokens": 1000, "completion_tokens": 20, "prompt_tokens_details": {"cached_tokens": 600}}}

    assert _usage(body) == Usage(input_tokens=400, output_tokens=20, cache_read_tokens=600)
    assert _usage({"usage": {"prompt_tokens": 9, "completion_tokens": 1}}) == Usage(input_tokens=9, output_tokens=1)
    assert _usage({}) is None
    assert _usage({"usage": "x"}) is None


# -- the endpoints and the log line --------------------------------------------------------------------------------------

TOKEN = "test-service-token"
QUESTION = "Que medidas técnicas e organizativas devo ter para gerir riscos nos meus ativos?"
AGENT_TOOL = {"name": "list_assets", "description": "Lists assets.", "parameters": {"type": "object", "properties": {}}}
SECRET_CONTEXT = "NIF 999999990 segredo-do-cliente"


def post(provider, path, body):
    app = create_app(provider=provider, service_token=SecretStr(TOKEN))
    with TestClient(app) as client:
        return client.post(path, json=body, headers={"Authorization": f"Bearer {TOKEN}"})


def agent_body(**extra):
    context = {"untrusted": {"question": [QUESTION], "note": SECRET_CONTEXT}}
    return {"task": "question", "context": context, "tools": [AGENT_TOOL], **extra}


def test_an_agent_step_reports_its_usage_in_the_contract_shape(caplog):
    usage = Usage(input_tokens=100, output_tokens=20, cache_read_tokens=900, cache_write_tokens=0)
    step = StepResult(
        text="Vou ver.", tool_calls=(ToolCall("c1", "list_assets", {}),), model="m", usage=usage
    )

    with caplog.at_level("INFO", logger="ai_service.usage"):
        response = post(FakeProvider(steps=[step]), "/v1/agent/turns", agent_body())

    body = response.json()
    contract_validator("AgentStep").validate(body)
    assert body["usage"] == {
        "inputTokens": 100,
        "outputTokens": 20,
        "cacheReadTokens": 900,
        "cacheWriteTokens": 0,
        "modelCalls": 1,
    }
    [line] = [r.getMessage() for r in caplog.records if r.name == "ai_service.usage"]
    assert line == (
        "ai_usage endpoint=agent_turn model=m calls=1 input=100 output=20 cache_read=900 cache_write=0 "
        f"cache_hit_ratio=0.90 tools=1 latency_ms={line.rsplit('=', 1)[1]}"
    )


def test_a_provider_that_reports_nothing_still_counts_its_calls():
    response = post(FakeProvider(steps=[StepResult(text="Olá.", tool_calls=(), model="m")]), "/v1/agent/turns", agent_body())

    body = response.json()
    contract_validator("AgentStep").validate(body)
    assert body["usage"] == {"modelCalls": 1}


def test_a_repaired_answer_adds_up_both_model_calls():
    past = {
        "toolCalls": [{"id": "call_1", "name": "list_assets", "arguments": {}}],
        "results": [
            {
                "callId": "call_1", "sectionId": "org:assets", "label": "Ativos", "status": "ok",
                "facts": [{"label": "Ativos críticos", "value": "3"}],
            }
        ],
    }
    first = StepResult(
        text="Neste momento a ligação é obrigatória e o repositório não está ligado.", tool_calls=(), model="m",
        usage=Usage(input_tokens=10, output_tokens=5, cache_write_tokens=800),
    )
    second = StepResult(
        text="Tem 3 ativos críticos [org:assets].", tool_calls=(), model="m",
        usage=Usage(input_tokens=12, output_tokens=6, cache_read_tokens=800),
    )

    body = post(FakeProvider(steps=[first, second]), "/v1/agent/turns", agent_body(steps=[past])).json()

    contract_validator("AgentStep").validate(body)
    assert body["usage"] == {
        "inputTokens": 22, "outputTokens": 11, "cacheReadTokens": 800, "cacheWriteTokens": 800, "modelCalls": 2,
    }


def test_the_log_line_holds_no_prompt_answer_or_client_data(caplog):
    step = StepResult(text=f"Resposta {SECRET_CONTEXT}", tool_calls=(), model="m", usage=Usage(input_tokens=1))

    with caplog.at_level("DEBUG"):
        post(FakeProvider(steps=[step]), "/v1/agent/turns", agent_body())

    lines = [r.getMessage() for r in caplog.records if r.name == "ai_service.usage"]
    assert len(lines) == 1
    assert "segredo" not in caplog.text and "999999990" not in caplog.text and QUESTION not in caplog.text
    assert "cache_hit_ratio=0.00" in lines[0] and "cache_read=n/a" in lines[0]


def test_a_draft_reports_the_usage_of_its_model_call():
    provider = FakeProvider(text="Rascunho.", usage=Usage(input_tokens=5, output_tokens=3))

    response = post(provider, "/v1/drafts", {"task": "question", "context": {"untrusted": {"question": [QUESTION]}}})

    assert response.status_code == 200, response.text
    body = response.json()
    contract_validator("AiDraft").validate(body)
    assert body["usage"] == {"inputTokens": 5, "outputTokens": 3, "modelCalls": 1}


def test_a_draft_without_reported_tokens_has_no_usage():
    response = post(FakeProvider(text="Rascunho."), "/v1/drafts", {"task": "question", "context": {"untrusted": {"question": [QUESTION]}}})

    assert "usage" not in response.json()


def test_usage_logger_writes_info_lines_without_extra_configuration():
    import logging

    from ai_service import usage

    assert usage.log.getEffectiveLevel() <= logging.INFO
    assert usage.log.handlers, "the line must be written even when the root logger stays at WARNING"
