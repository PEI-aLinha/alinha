"""Adapter for the Claude Messages API (Anthropic), for environments with demo data only.

Anthropic is not in EU_LLM_HOSTS, so this provider starts only with ALLOW_NON_EU_LLM=true,
which the Dockerfile sets to false. Never use it with client data: for that, anthropic_vertex
runs Claude in an EU region.
"""

import anthropic
import httpx2
from pydantic import SecretStr

from ai_service.providers.anthropic_tools import claude_step, usage_of
from ai_service.providers.base import (
    LlmResult,
    ProviderError,
    ProviderTimeout,
    ProviderTruncated,
    StepResult,
    ToolSpec,
    Turn,
)

# The model cannot be prefilled, and the answer has no fixed schema across tasks, so JSON is
# asked for in the system prompt. structured.py still checks it (and strips a Markdown fence).
JSON_INSTRUCTION = (
    "\n\nAnswer with one JSON object only: no text before or after it, no Markdown fence."
)

# Safety net for runaway output, as in openai_compat.
MAX_CHARS_PER_TOKEN = 8


class AnthropicApiProvider:
    def __init__(
        self,
        *,
        base_url: str,
        model: str,
        api_key: SecretStr,
        timeout_seconds: float,
        max_output_tokens: int = 4096,
        prompt_cache: bool = True,
        http_client: httpx2.AsyncClient | None = None,
    ) -> None:
        self._model = model
        self._timeout_seconds = timeout_seconds
        self._max_output_tokens = max_output_tokens
        self._prompt_cache = prompt_cache
        # No SDK retries: the core's AI Gateway owns retries and the circuit breaker.
        self._client = anthropic.AsyncAnthropic(
            api_key=api_key.get_secret_value(),
            base_url=base_url,
            timeout=timeout_seconds,
            max_retries=0,
            http_client=http_client,
        )

    async def complete(self, *, system: str, user: str, json_output: bool = False) -> LlmResult:
        try:
            message = await self._client.messages.create(
                model=self._model,
                max_tokens=self._max_output_tokens,  # output goes to a paid LLM: always bounded
                system=system + JSON_INSTRUCTION if json_output else system,
                messages=[{"role": "user", "content": user}],
            )
        except anthropic.APITimeoutError as e:
            raise ProviderTimeout(f"no answer within {self._timeout_seconds}s") from e
        except anthropic.APIConnectionError as e:
            raise ProviderError(f"request failed: {type(e).__name__}") from e
        except anthropic.APIStatusError as e:
            raise ProviderError(f"provider returned HTTP {e.status_code}") from e

        if message.stop_reason == "max_tokens":
            raise ProviderTruncated(f"completion hit max_tokens={self._max_output_tokens}")
        if message.stop_reason == "refusal":
            raise ProviderError("the model declined the request")

        # Thinking blocks are skipped: only the text blocks are the answer.
        text = "".join(block.text for block in message.content if block.type == "text")
        if not text.strip():
            raise ProviderError("empty completion")
        if len(text) > self._max_output_tokens * MAX_CHARS_PER_TOKEN:
            raise ProviderError("completion longer than the output limit allows")

        model = message.model if isinstance(message.model, str) and message.model.strip() else self._model
        return LlmResult(text=text, model=model, usage=usage_of(message))

    async def step(
        self, *, system: str, turns: list[Turn], tools: list[ToolSpec], timeout: float, answer_only: bool = False
    ) -> StepResult:
        return await claude_step(
            self._client,
            model=self._model,
            provenance=None,
            system=system,
            turns=turns,
            tools=tools,
            max_output_tokens=self._max_output_tokens,
            timeout=timeout,
            answer_only=answer_only,
            prompt_cache=self._prompt_cache,
        )

    async def aclose(self) -> None:
        await self._client.close()
