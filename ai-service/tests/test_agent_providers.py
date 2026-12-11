"""step(): one model call that may return tool calls, in each provider that has it."""

import asyncio
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock

import anthropic
import httpx
import httpx2
import pytest
import respx
from pydantic import SecretStr

from ai_service.config import ANTHROPIC_DEFAULT_BASE_URL
from ai_service.providers.anthropic_api import AnthropicApiProvider
from ai_service.providers.anthropic_vertex import AnthropicVertexProvider
from ai_service.providers.base import (
    ProviderError,
    ProviderTimeout,
    ProviderTruncated,
    ToolCall,
    ToolSpec,
    Turn,
    supports_tools,
)
from ai_service.providers.fake import FakeProvider
from ai_service.providers.gemini_vertex import GeminiVertexProvider
from ai_service.providers.openai_compat import OpenAiCompatProvider

MODEL = "claude-opus-5-5"
SPEC = ToolSpec("list_assets", "Lists assets.", {"type": "object", "properties": {}})
CALLS = (ToolCall("toolu_1", "list_assets", {"q": "á"}), ToolCall("toolu_2", "list_assets", {}))
HISTORY = [
    Turn("user", "QUESTION"),
    Turn("assistant", "Vou ver.", tool_calls=CALLS),
    Turn("tool", '{"untrusted_tool_result": 1}', call_id="toolu_1"),
    Turn("tool", '{"untrusted_tool_result": 2}', call_id="toolu_2"),
]
THINKING = {"type": "thinking", "thinking": "", "signature": "sig"}
TOOL_USE = [
    {"type": "tool_use", "id": "toolu_1", "name": "list_assets", "input": {"q": "á"}},
    {"type": "tool_use", "id": "toolu_2", "name": "list_assets", "input": {}},
]


def test_providers_with_step_support_tools():
    for cls in (AnthropicApiProvider, AnthropicVertexProvider, OpenAiCompatProvider, FakeProvider):
        assert supports_tools(cls.__new__(cls))
    assert not supports_tools(GeminiVertexProvider.__new__(GeminiVertexProvider))


# -- Claude (Anthropic API and Vertex AI share the request and response mapping) ----------------------------------------


def reply(content, stop_reason="tool_use"):
    return {
        "id": "msg_test",
        "type": "message",
        "role": "assistant",
        "model": MODEL,
        "content": content,
        "stop_reason": stop_reason,
        "stop_sequence": None,
        "usage": {"input_tokens": 10, "output_tokens": 5},
    }


class Claude:
    """An Anthropic API provider over a mock transport."""

    def __init__(self, body=None, status=200, error=None, max_output_tokens=100):
        self.requests = []

        def handler(request):
            self.requests.append(json.loads(request.content))
            if error:
                raise error
            return httpx2.Response(status, json=body or reply([{"type": "text", "text": "Olá."}], "end_turn"))

        self.provider = AnthropicApiProvider(
            base_url=ANTHROPIC_DEFAULT_BASE_URL,
            model=MODEL,
            api_key=SecretStr("sk-ant-test"),
            timeout_seconds=60,
            max_output_tokens=max_output_tokens,
            http_client=httpx2.AsyncClient(transport=httpx2.MockTransport(handler)),
        )

    async def step(self, turns=(Turn("user", "QUESTION"),), tools=(SPEC,), timeout=5, **kwargs):
        return await self.provider.step(system="SYS", turns=list(turns), tools=list(tools), timeout=timeout, **kwargs)


async def test_claude_sends_the_tools_and_the_history_as_tool_use_and_tool_result():
    claude = Claude()

    await claude.step(turns=HISTORY)

    [body] = claude.requests
    assert body["system"] == "SYS"
    assert body["max_tokens"] == 100
    assert body["tools"] == [{"name": "list_assets", "description": "Lists assets.", "input_schema": SPEC.parameters}]
    assert "tool_choice" not in body
    assert body["messages"] == [
        {"role": "user", "content": "QUESTION"},
        {"role": "assistant", "content": [{"type": "text", "text": "Vou ver."}, *TOOL_USE]},
        {
            "role": "user",
            "content": [
                {"type": "tool_result", "tool_use_id": "toolu_1", "content": '{"untrusted_tool_result": 1}'},
                {"type": "tool_result", "tool_use_id": "toolu_2", "content": '{"untrusted_tool_result": 2}'},
            ],
        },
    ]


async def test_claude_returns_the_tool_calls_and_keeps_the_thinking_to_replay_it():
    content = [THINKING, {"type": "text", "text": "Vou ver."}, *TOOL_USE]
    first = await Claude(reply(content)).step()

    assert first.tool_calls == CALLS
    assert (first.text, first.model) == ("Vou ver.", MODEL)
    assert first.opaque

    second = Claude()
    turns = [Turn("user", "QUESTION"), Turn("assistant", first.text, tool_calls=CALLS, opaque=first.opaque), *HISTORY[2:]]
    await second.step(turns=turns)

    # Unchanged: a thinking block is only accepted as the model wrote it.
    assert second.requests[0]["messages"][1]["content"] == content


async def test_claude_keeps_no_state_without_thinking():
    result = await Claude(reply(TOOL_USE)).step()

    assert result.opaque is None
    assert result.text == ""


@pytest.mark.parametrize("opaque", ["not json", "{}", '[{"type": "image"}]', json.dumps([THINKING, TOOL_USE[0]])])
async def test_claude_ignores_a_state_that_does_not_match_the_calls(opaque):
    claude = Claude()

    await claude.step(turns=[HISTORY[0], Turn("assistant", "", tool_calls=CALLS, opaque=opaque), *HISTORY[2:]])

    assert claude.requests[0]["messages"][1]["content"] == TOOL_USE


async def test_claude_keeps_each_steps_results_with_its_own_calls():
    claude = Claude()
    second = ToolCall("toolu_3", "list_assets", {})
    turns = [*HISTORY, Turn("assistant", "", tool_calls=(second,)), Turn("tool", "THIRD", call_id="toolu_3")]

    await claude.step(turns=turns)

    messages = claude.requests[0]["messages"]
    assert [m["role"] for m in messages] == ["user", "assistant", "user", "assistant", "user"]
    assert [b["tool_use_id"] for b in messages[2]["content"]] == ["toolu_1", "toolu_2"]
    assert [b["tool_use_id"] for b in messages[4]["content"]] == ["toolu_3"]


async def test_claude_without_tools_replays_the_results_as_plain_text():
    # The API refuses tool_use and tool_result blocks in a request that defines no tools.
    claude = Claude()

    await claude.step(turns=HISTORY, tools=[])

    [body] = claude.requests
    assert "tools" not in body
    assert body["messages"] == [
        {"role": "user", "content": "QUESTION"},
        {"role": "assistant", "content": "Vou ver."},
        {
            "role": "user",
            "content": [
                {"type": "text", "text": '{"untrusted_tool_result": 1}'},
                {"type": "text", "text": '{"untrusted_tool_result": 2}'},
            ],
        },
    ]


async def test_claude_forces_an_answer_with_the_history_as_the_model_wrote_it():
    # Sonnet 5.5 ties thinking blocks to the tools and the earlier turns: both must stay as they were.
    content = [THINKING, *TOOL_USE]
    first = await Claude(reply(content)).step()
    claude = Claude()
    turns = [Turn("user", "QUESTION"), Turn("assistant", "", tool_calls=CALLS, opaque=first.opaque), *HISTORY[2:]]

    await claude.step(turns=turns, answer_only=True)

    [body] = claude.requests
    assert body["tool_choice"] == {"type": "none"}
    assert [t["name"] for t in body["tools"]] == ["list_assets"]
    assert body["messages"][1]["content"] == content
    assert [b["type"] for b in body["messages"][2]["content"]] == ["tool_result", "tool_result"]


async def test_claude_takes_the_service_output_limit_without_streaming():
    # The SDK refuses some large non-streaming requests; the deployed limit must not be one.
    claude = Claude(max_output_tokens=24576)

    await claude.step()

    assert claude.requests[0]["max_tokens"] == 24576


async def test_claude_refuses_an_answer_cut_by_the_context_window():
    with pytest.raises(ProviderTruncated):
        await Claude(reply([{"type": "text", "text": "Tem 3"}], "model_context_window_exceeded")).step()


async def test_claude_final_text_has_no_tool_calls():
    result = await Claude().step()

    assert (result.text, result.tool_calls, result.opaque) == ("Olá.", (), None)


@pytest.mark.parametrize(
    ("body", "error"),
    [
        (reply([{"type": "text", "text": "x"}], "refusal"), ProviderError),
        (reply(TOOL_USE, "max_tokens"), ProviderTruncated),
        (reply([], "end_turn"), ProviderError),
        (reply([], "tool_use"), ProviderError),
        (reply([{"type": "text", "text": "x" * 801}], "end_turn"), ProviderError),
    ],
)
async def test_claude_refuses_an_unusable_reply(body, error):
    with pytest.raises(error):
        await Claude(body).step()


@pytest.mark.parametrize(
    ("kwargs", "error"),
    [
        ({"status": 500, "body": {"type": "error"}}, ProviderError),
        ({"error": httpx2.ConnectError("down")}, ProviderError),
        ({"error": httpx2.ReadTimeout("slow")}, ProviderTimeout),
    ],
)
async def test_claude_maps_the_errors_like_complete(kwargs, error):
    with pytest.raises(error):
        await Claude(**kwargs).step()


def vertex(answer=None, error=None, delay=0.0):
    async def create(**kwargs):
        if delay:
            await asyncio.sleep(delay)
        if error:
            raise error
        return answer

    client = MagicMock()
    client.messages.create = AsyncMock(side_effect=create)
    provider = AnthropicVertexProvider(
        project="p", region="europe-west1", model="m", credentials=object(), timeout_seconds=60, client=client
    )
    return provider, client


def block(**fields):
    return SimpleNamespace(**fields, model_dump=lambda **_: dict(fields))


async def test_vertex_steps_like_the_anthropic_api_with_its_own_provenance():
    answer = SimpleNamespace(content=[block(**THINKING), block(**TOOL_USE[0])], stop_reason="tool_use", model="m")
    provider, client = vertex(answer)

    result = await provider.step(system="SYS", turns=[Turn("user", "Q")], tools=[SPEC], timeout=5)

    assert result.tool_calls == CALLS[:1]
    assert result.model == "vertex/europe-west1/m"
    assert json.loads(result.opaque) == [THINKING, TOOL_USE[0]]
    assert client.messages.create.call_args.kwargs["tools"][0]["input_schema"] == SPEC.parameters


async def test_vertex_step_forces_an_answer_the_same_way():
    answer = SimpleNamespace(content=[block(type="text", text="Olá.")], stop_reason="end_turn", model="m")
    provider, client = vertex(answer)

    await provider.step(system="s", turns=HISTORY, tools=[SPEC], timeout=5, answer_only=True)

    assert client.messages.create.call_args.kwargs["tool_choice"] == {"type": "none"}
    assert client.messages.create.call_args.kwargs["tools"][0]["name"] == "list_assets"


async def test_vertex_step_stops_at_the_request_deadline():
    provider, _ = vertex(delay=5)

    with pytest.raises(ProviderTimeout):
        await provider.step(system="s", turns=[Turn("user", "Q")], tools=[], timeout=0.01)


async def test_vertex_step_maps_an_api_error():
    error = anthropic.APIConnectionError(request=httpx.Request("POST", "https://example.eu"))
    provider, _ = vertex(error=error)

    with pytest.raises(ProviderError):
        await provider.step(system="s", turns=[Turn("user", "Q")], tools=[], timeout=5)


# -- OpenAI-compatible --------------------------------------------------------------------------------------------------

BASE_URL = "https://llm.example.eu/v1"
ENDPOINT = f"{BASE_URL}/chat/completions"


def completion(content="Olá.", tool_calls=None, finish_reason="stop"):
    message = {"role": "assistant", "content": content}
    if tool_calls is not None:
        message["tool_calls"] = tool_calls
    return {"model": "eu-model-2025", "choices": [{"message": message, "finish_reason": finish_reason}]}


def function_call(id="c1", arguments='{"q": "á"}', name="list_assets"):
    return {"id": id, "type": "function", "function": {"name": name, "arguments": arguments}}


@pytest.fixture
async def compat():
    provider = OpenAiCompatProvider(
        base_url=BASE_URL, model="eu-model", api_key=SecretStr("sk-test"), timeout_seconds=60, max_output_tokens=100
    )
    yield provider
    await provider.aclose()


@pytest.fixture
def mock():
    with respx.mock(assert_all_called=False) as m:
        yield m


async def run(provider, turns=(Turn("user", "QUESTION"),), tools=(SPEC,), timeout=5):
    return await provider.step(system="SYS", turns=list(turns), tools=list(tools), timeout=timeout)


async def test_openai_sends_the_tools_and_the_history(compat, mock):
    route = mock.post(ENDPOINT).respond(200, json=completion())

    await run(compat, turns=HISTORY)

    body = json.loads(route.calls.last.request.content)
    assert body["tools"] == [
        {"type": "function", "function": {"name": "list_assets", "description": "Lists assets.", "parameters": SPEC.parameters}}
    ]
    assert body["max_tokens"] == 100
    system, user, assistant, first, second = body["messages"]
    assert (system, user) == ({"role": "system", "content": "SYS"}, {"role": "user", "content": "QUESTION"})
    assert assistant["content"] == "Vou ver."
    assert [c["id"] for c in assistant["tool_calls"]] == ["toolu_1", "toolu_2"]
    assert json.loads(assistant["tool_calls"][0]["function"]["arguments"]) == {"q": "á"}
    assert first == {"role": "tool", "tool_call_id": "toolu_1", "content": '{"untrusted_tool_result": 1}'}
    assert second["tool_call_id"] == "toolu_2"


async def test_openai_without_tools_sends_none(compat, mock):
    route = mock.post(ENDPOINT).respond(200, json=completion())

    result = await run(compat, tools=[])

    assert "tools" not in json.loads(route.calls.last.request.content)
    assert (result.text, result.tool_calls, result.model, result.opaque) == ("Olá.", (), "eu-model-2025", None)

async def test_openai_without_tools_replays_the_results_as_plain_text(compat, mock):
    sent = mock.post(url__regex=".*/chat/completions").mock(return_value=httpx.Response(200, json=completion()))
    turns = (
        Turn("user", "QUESTION"),
        Turn("assistant", "", tool_calls=(ToolCall("c1", "list_assets", {}), ToolCall("c2", "list_risks", {}))),
        Turn("tool", "FIRST", call_id="c1"),
        Turn("tool", "SECOND", call_id="c2"),
    )

    await run(compat, turns=turns, tools=())

    assert json.loads(sent.calls.last.request.content)["messages"][1:] == [
        {"role": "user", "content": "QUESTION"},
        {"role": "user", "content": "FIRST\n\nSECOND"},
    ]


async def test_openai_forced_to_answer_sends_no_tools_and_no_tool_messages(compat, mock):
    route = mock.post(ENDPOINT).respond(200, json=completion())

    await compat.step(system="SYS", turns=list(HISTORY), tools=[SPEC], timeout=5, answer_only=True)

    body = json.loads(route.calls.last.request.content)
    assert "tools" not in body
    assert [m["role"] for m in body["messages"]] == ["system", "user", "assistant", "user"]


async def test_openai_returns_the_tool_calls(compat, mock):
    calls = [function_call(), function_call("c2", "")]
    mock.post(ENDPOINT).respond(200, json=completion(None, calls, "tool_calls"))

    result = await run(compat)

    assert result.text == ""
    assert result.tool_calls == (ToolCall("c1", "list_assets", {"q": "á"}), ToolCall("c2", "list_assets", {}))


@pytest.mark.parametrize(
    "body",
    [
        completion(None, [function_call(arguments="{not json")]),
        completion(None, [function_call(arguments="[1]")]),
        completion(None, [{"id": "c1"}]),
        completion(None, "no"),
        completion(""),
        completion("x" * 801),
        completion(["not text"], [function_call()]),
        {"choices": []},
    ],
)
async def test_openai_refuses_an_unusable_reply(compat, mock, body):
    mock.post(ENDPOINT).respond(200, json=body)

    with pytest.raises(ProviderError):
        await run(compat)


async def test_openai_cut_off_reply(compat, mock):
    mock.post(ENDPOINT).respond(200, json=completion(None, [function_call()], "length"))

    with pytest.raises(ProviderTruncated):
        await run(compat)


@pytest.mark.parametrize(
    ("side_effect", "error"),
    [
        (httpx.ReadTimeout("slow"), ProviderTimeout),
        (httpx.ConnectError("down"), ProviderError),
        (httpx.Response(500), ProviderError),
    ],
)
async def test_openai_maps_the_errors_like_complete(compat, mock, side_effect, error):
    route = mock.post(ENDPOINT)
    route.side_effect = [side_effect]

    with pytest.raises(error):
        await run(compat)


async def test_openai_step_stops_at_the_request_deadline(compat, mock):
    async def slow(request):
        await asyncio.sleep(5)

    mock.post(ENDPOINT).mock(side_effect=slow)

    with pytest.raises(ProviderTimeout):
        await run(compat, timeout=0.01)
