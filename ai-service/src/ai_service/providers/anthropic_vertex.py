"""Claude on Google Vertex AI, in an EU region (issue #146).

The Anthropic API itself cannot guarantee EU processing (its `inference_geo` only offers `global` or `us`), so Claude
is reached through Vertex AI. Current Claude models reject `temperature`, so none is sent.
"""

import asyncio
from typing import Any

import anthropic

from ai_service.providers.anthropic_api import JSON_INSTRUCTION
from ai_service.providers.base import LlmResult, ProviderError, ProviderTimeout, ProviderTruncated
from ai_service.providers.vertex import provenance_model

# Apart from the imports above, which complete() uses.
from ai_service.providers.anthropic_tools import claude_step, usage_of
from ai_service.providers.base import StepResult, ToolSpec, Turn


class AnthropicVertexProvider:
    def __init__(
        self,
        *,
        project: str,
        region: str,
        model: str,
        credentials: Any,
        timeout_seconds: float,
        max_output_tokens: int = 4096,
        prompt_cache: bool = True,
        client: anthropic.AsyncAnthropicVertex | None = None,
    ) -> None:
        self._region = region
        self._model = model
        self._timeout_seconds = timeout_seconds
        self._max_output_tokens = max_output_tokens
        self._prompt_cache = prompt_cache
        self._client = client or anthropic.AsyncAnthropicVertex(
            project_id=project,
            region=region,
            credentials=credentials,
            timeout=timeout_seconds,
            max_retries=0,  # a retry inside a user request is the AI Gateway's decision (#35), not the SDK's
        )

    async def complete(self, *, system: str, user: str, json_output: bool = False) -> LlmResult:
        try:
            async with asyncio.timeout(self._timeout_seconds):
                message = await self._client.messages.create(
                    model=self._model,
                    system=system + JSON_INSTRUCTION if json_output else system,
                    messages=[{"role": "user", "content": user}],
                    max_tokens=self._max_output_tokens,  # output goes to a paid LLM: always bounded
                )
        except (TimeoutError, anthropic.APITimeoutError) as e:
            raise ProviderTimeout(f"no answer within {self._timeout_seconds}s") from e
        except anthropic.APIError as e:
            raise ProviderError(f"provider call failed: {type(e).__name__}") from e

        if message.stop_reason == "refusal":
            raise ProviderError("the model refused to answer")
        if message.stop_reason == "max_tokens":
            raise ProviderTruncated(f"completion hit max_tokens={self._max_output_tokens}")
        text = "".join(block.text for block in message.content if getattr(block, "type", None) == "text")
        if not text.strip():
            raise ProviderError("empty completion")
        return LlmResult(text=text, model=provenance_model(self._region, self._model), usage=usage_of(message))

    async def step(
        self, *, system: str, turns: list[Turn], tools: list[ToolSpec], timeout: float, answer_only: bool = False
    ) -> StepResult:
        return await claude_step(
            self._client,
            model=self._model,
            provenance=provenance_model(self._region, self._model),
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
