"""One tool-calling step of Claude, shared by the Anthropic API and Vertex AI adapters."""

import asyncio
import json
from typing import Any

import anthropic

from ai_service.providers.base import (
    ProviderError,
    ProviderTimeout,
    ProviderTruncated,
    StepResult,
    ToolCall,
    ToolSpec,
    Turn,
)

_THINKING_BLOCKS = ("thinking", "redacted_thinking")
_REPLAYABLE_BLOCKS = (*_THINKING_BLOCKS, "text", "tool_use")
# Safety net for runaway output, as in complete().
MAX_CHARS_PER_TOKEN = 8


async def claude_step(
    client: Any,
    *,
    model: str,
    provenance: str | None,
    system: str,
    turns: list[Turn],
    tools: list[ToolSpec],
    max_output_tokens: int,
    timeout: float,
    answer_only: bool = False,
) -> StepResult:
    """One Messages API call. ``provenance`` names the model in the result; None takes the one that answered."""
    arguments: dict[str, Any] = {"model": model, "system": system, "max_tokens": max_output_tokens}
    if tools:
        arguments["tools"] = [
            {"name": t.name, "description": t.description, "input_schema": {"type": "object", **t.parameters}}
            for t in tools
        ]
        # Not by leaving the tools out: the model's thinking blocks are only valid with the same tools and earlier turns.
        if answer_only:
            arguments["tool_choice"] = {"type": "none"}
    arguments["messages"] = _messages(turns, with_tools=bool(tools))
    try:
        async with asyncio.timeout(timeout):
            message = await client.messages.create(**arguments)
    except (TimeoutError, anthropic.APITimeoutError) as e:
        raise ProviderTimeout(f"no answer within {timeout}s") from e
    except anthropic.APIStatusError as e:
        raise ProviderError(f"provider returned HTTP {e.status_code}") from e
    except anthropic.APIError as e:
        raise ProviderError(f"request failed: {type(e).__name__}") from e

    answered = getattr(message, "model", None)
    if provenance is None:
        provenance = answered if isinstance(answered, str) and answered.strip() else model
    return _result(message, provenance, max_output_tokens)


def _result(message: Any, model: str, max_output_tokens: int) -> StepResult:
    if message.stop_reason == "refusal":
        raise ProviderError("the model refused to answer")
    if message.stop_reason == "max_tokens":
        raise ProviderTruncated(f"completion hit max_tokens={max_output_tokens}")
    if message.stop_reason == "model_context_window_exceeded":
        raise ProviderTruncated("completion hit the model's context window")
    text = "".join(block.text for block in message.content if block.type == "text")
    if len(text) > max_output_tokens * MAX_CHARS_PER_TOKEN:
        raise ProviderError("completion longer than the output limit allows")

    calls: tuple[ToolCall, ...] = ()
    if message.stop_reason == "tool_use":
        calls = tuple(ToolCall(b.id, b.name, b.input) for b in message.content if b.type == "tool_use")
        if not calls or not all(isinstance(c.arguments, dict) for c in calls):
            raise ProviderError("unexpected response shape")
    elif not text.strip():
        raise ProviderError("empty completion")

    opaque = None
    # Thinking blocks must come back exactly as written, in their place among the others.
    if calls and any(block.type in _THINKING_BLOCKS for block in message.content):
        opaque = json.dumps([b.model_dump(mode="json", exclude_none=True) for b in message.content], ensure_ascii=False)
    return StepResult(text=text, tool_calls=calls, model=model, opaque=opaque)


def _messages(turns: list[Turn], *, with_tools: bool) -> list[dict[str, Any]]:
    """``turns`` as Messages API messages; the results of one assistant turn share one user message.

    Without tools the earlier calls are replayed as plain text: the API refuses tool_use and tool_result blocks in a
    request that defines no tools.
    """
    messages: list[dict[str, Any]] = []
    results: list[dict[str, Any]] = []
    for turn in turns:
        if turn.role == "tool":
            block = (
                {"type": "tool_result", "tool_use_id": turn.call_id, "content": turn.text}
                if with_tools
                else {"type": "text", "text": turn.text}
            )
            results = [*results, block]
            continue
        if results:
            messages.append({"role": "user", "content": results})
            results = []
        if turn.role == "user":
            messages.append({"role": "user", "content": turn.text})
        elif with_tools:
            messages.append({"role": "assistant", "content": _replayed(turn) or _rebuilt(turn)})
        elif turn.text.strip():
            messages.append({"role": "assistant", "content": turn.text})
    if results:
        messages.append({"role": "user", "content": results})
    return messages


def _rebuilt(turn: Turn) -> list[dict[str, Any]]:
    text = [{"type": "text", "text": turn.text}] if turn.text.strip() else []
    return text + [{"type": "tool_use", "id": c.id, "name": c.name, "input": c.arguments} for c in turn.tool_calls]


def _replayed(turn: Turn) -> list[dict[str, Any]] | None:
    """The blocks kept in ``turn.opaque``, or None when it is not this turn's (then the turn is rebuilt without them)."""
    if not turn.opaque:
        return None
    try:
        blocks = json.loads(turn.opaque)
    except ValueError:
        return None
    if not isinstance(blocks, list) or not all(
        isinstance(b, dict) and b.get("type") in _REPLAYABLE_BLOCKS for b in blocks
    ):
        return None
    kept = [(b.get("id"), b.get("name")) for b in blocks if b["type"] == "tool_use"]
    return blocks if kept == [(c.id, c.name) for c in turn.tool_calls] else None
