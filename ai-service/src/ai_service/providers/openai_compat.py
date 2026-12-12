"""Adapter for any provider exposing an OpenAI-compatible Chat Completions API.

Many providers (including EU-hosted ones) and self-hosted servers (vLLM, Ollama)
speak this protocol, so the vendor is chosen only by LLM_BASE_URL and LLM_MODEL.
"""

import asyncio
import json
from typing import Any

import httpx
from pydantic import SecretStr

from ai_service.providers.base import (
    LlmResult,
    ProviderError,
    ProviderTimeout,
    ProviderTruncated,
    StepResult,
    ToolCall,
    ToolSpec,
    Turn,
    Usage,
)

# Safety net for providers that ignore max_tokens: a token is 3-4 characters, so this
# leaves a wide margin before treating the text as runaway output.
MAX_CHARS_PER_TOKEN = 8


class OpenAiCompatProvider:
    def __init__(
        self,
        *,
        base_url: str,
        model: str,
        api_key: SecretStr,
        timeout_seconds: float,
        max_output_tokens: int = 4096,
        client: httpx.AsyncClient | None = None,
    ) -> None:
        self._model = model
        self._timeout_seconds = timeout_seconds
        self._max_output_tokens = max_output_tokens
        # Do not set follow_redirects=True: httpx does not follow redirects by default, so a
        # redirect can never take the API key and client context to a host outside EU_LLM_HOSTS.
        self._client = client or httpx.AsyncClient(
            base_url=base_url.rstrip("/"),
            headers={"Authorization": f"Bearer {api_key.get_secret_value()}"},
            timeout=timeout_seconds,
        )

    async def complete(self, *, system: str, user: str, json_output: bool = False) -> LlmResult:
        payload = {
            "model": self._model,
            "messages": [
                {"role": "system", "content": system},
                {"role": "user", "content": user},
            ],
            "temperature": 0.2,
            "max_tokens": self._max_output_tokens,  # output goes to a paid LLM: always bounded
        }
        if json_output:
            # JSON mode of the Chat Completions API (Mistral and Scaleway support it).
            payload["response_format"] = {"type": "json_object"}

        response = await self._post(payload, self._timeout_seconds)
        try:
            body = response.json()
            choice = body["choices"][0]
            text = choice["message"]["content"]
            finish_reason = choice.get("finish_reason")
        except (ValueError, KeyError, IndexError, TypeError, AttributeError) as e:
            raise ProviderError("unexpected response shape") from e

        # A cut-off roadmap must not come back as a normal draft.
        if finish_reason == "length":
            raise ProviderTruncated(f"completion hit max_tokens={self._max_output_tokens}")
        if not isinstance(text, str) or not text.strip():
            raise ProviderError("empty completion")
        if len(text) > self._max_output_tokens * MAX_CHARS_PER_TOKEN:
            raise ProviderError("completion longer than the output limit allows")

        return LlmResult(text=text, model=self._provenance(body), usage=_usage(body))

    async def step(
        self, *, system: str, turns: list[Turn], tools: list[ToolSpec], timeout: float, answer_only: bool = False
    ) -> StepResult:
        # Backends differ on tool_choice "none": forced to answer, none are sent.
        tools = [] if answer_only else tools
        payload: dict[str, Any] = {
            "model": self._model,
            "messages": [{"role": "system", "content": system}, *_messages(turns, with_tools=bool(tools))],
            "temperature": 0.2,
            "max_tokens": self._max_output_tokens,
        }
        if tools:
            payload["tools"] = [
                {"type": "function", "function": {"name": t.name, "description": t.description, "parameters": t.parameters}}
                for t in tools
            ]

        response = await self._post(payload, timeout)
        try:
            body = response.json()
            choice = body["choices"][0]
            message = choice["message"]
            text = message.get("content") or ""
            calls = tuple(_tool_call(c) for c in message.get("tool_calls") or ())
            finish_reason = choice.get("finish_reason")
        except (ValueError, KeyError, IndexError, TypeError, AttributeError) as e:
            raise ProviderError("unexpected response shape") from e

        if finish_reason == "length":
            raise ProviderTruncated(f"completion hit max_tokens={self._max_output_tokens}")
        if not isinstance(text, str):
            raise ProviderError("unexpected response shape")
        if not calls and not text.strip():
            raise ProviderError("empty completion")
        if len(text) > self._max_output_tokens * MAX_CHARS_PER_TOKEN:
            raise ProviderError("completion longer than the output limit allows")
        return StepResult(text=text, tool_calls=calls, model=self._provenance(body), usage=_usage(body))

    async def _post(self, payload: dict[str, Any], timeout: float) -> httpx.Response:
        try:
            async with asyncio.timeout(timeout):
                response = await self._client.post("/chat/completions", json=payload)
        except (TimeoutError, httpx.TimeoutException) as e:
            raise ProviderTimeout(f"no answer within {timeout}s") from e
        except httpx.RequestError as e:
            raise ProviderError(f"request failed: {type(e).__name__}") from e

        if response.status_code != 200:
            raise ProviderError(f"provider returned HTTP {response.status_code}")
        return response

    def _provenance(self, body: dict[str, Any]) -> str:
        # Provenance (RNF14): use the provider's model name only if it is a real string;
        # anything else would break AiDraft validation and surface as a 500.
        model = body.get("model")
        return model if isinstance(model, str) and model.strip() else self._model

    async def aclose(self) -> None:
        await self._client.aclose()


def _count(value: Any) -> int | None:
    return value if isinstance(value, int) and not isinstance(value, bool) and value >= 0 else None


def _usage(body: dict[str, Any]) -> Usage | None:
    """Chat Completions usage; prompt_tokens includes the cached ones, so they are taken out of the input count."""
    raw = body.get("usage")
    if not isinstance(raw, dict):
        return None
    prompt = _count(raw.get("prompt_tokens"))
    details = raw.get("prompt_tokens_details")
    cached = _count(details.get("cached_tokens")) if isinstance(details, dict) else None
    uncached = prompt - cached if prompt is not None and cached is not None and cached <= prompt else prompt
    usage = Usage(input_tokens=uncached, output_tokens=_count(raw.get("completion_tokens")), cache_read_tokens=cached)
    return usage if usage != Usage() else None


def _messages(turns: list[Turn], *, with_tools: bool) -> list[dict[str, Any]]:
    """``turns`` as Chat Completions messages.

    Without tools the earlier calls are replayed as plain text: some backends refuse tool messages in a request that
    defines no tools.
    """
    if with_tools:
        return [_message(t) for t in turns]
    messages: list[dict[str, Any]] = []
    results: list[str] = []
    for turn in turns:
        if turn.role == "tool":
            results = [*results, turn.text or ""]
            continue
        if results:
            messages.append({"role": "user", "content": "\n\n".join(results)})
            results = []
        if turn.role == "user" or (turn.text or "").strip():
            messages.append({"role": turn.role, "content": turn.text})
    if results:
        messages.append({"role": "user", "content": "\n\n".join(results)})
    return messages


def _message(turn: Turn) -> dict[str, Any]:
    if turn.role == "tool":
        return {"role": "tool", "tool_call_id": turn.call_id, "content": turn.text}
    if not turn.tool_calls:
        return {"role": turn.role, "content": turn.text}
    return {
        "role": turn.role,
        "content": turn.text or None,
        "tool_calls": [
            {
                "id": c.id,
                "type": "function",
                "function": {"name": c.name, "arguments": json.dumps(c.arguments, ensure_ascii=False)},
            }
            for c in turn.tool_calls
        ],
    }


def _tool_call(raw: dict[str, Any]) -> ToolCall:
    """Raises KeyError, TypeError or ValueError on anything but a function call with a JSON object as arguments."""
    function = raw["function"]
    arguments = json.loads(function["arguments"] or "{}")
    if not isinstance(function["name"], str) or not isinstance(arguments, dict):
        raise ValueError("not a function call")
    return ToolCall(id=str(raw.get("id") or ""), name=function["name"], arguments=arguments)
