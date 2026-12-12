"""Gemini on Google Vertex AI, in an EU region (issue #146).

The Gemini Developer API gives no EU-processing guarantee, so Gemini is reached through Vertex AI.
"""

import asyncio
from typing import Any

from google import genai
from google.genai import errors, types

from ai_service.providers.base import LlmResult, ProviderError, ProviderTimeout, ProviderTruncated
from ai_service.providers.vertex import provenance_model


class GeminiVertexProvider:
    def __init__(
        self,
        *,
        project: str,
        region: str,
        model: str,
        credentials: Any,
        timeout_seconds: float,
        max_output_tokens: int = 4096,
        client: genai.Client | None = None,
    ) -> None:
        self._region = region
        self._model = model
        self._timeout_seconds = timeout_seconds
        self._max_output_tokens = max_output_tokens
        self._client = client or genai.Client(
            vertexai=True,
            project=project,
            location=region,
            credentials=credentials,
            http_options=types.HttpOptions(timeout=int(timeout_seconds * 1000)),
        )

    async def complete(self, *, system: str, user: str, json_output: bool = False) -> LlmResult:
        config = types.GenerateContentConfig(
            system_instruction=system,
            max_output_tokens=self._max_output_tokens,  # output goes to a paid LLM: always bounded
            temperature=0.2,
            response_mime_type="application/json" if json_output else None,
        )
        try:
            async with asyncio.timeout(self._timeout_seconds):
                response = await self._client.aio.models.generate_content(
                    model=self._model, contents=user, config=config
                )
        except TimeoutError as e:
            raise ProviderTimeout(f"no answer within {self._timeout_seconds}s") from e
        except errors.APIError as e:
            if e.code == 504:
                raise ProviderTimeout("the provider timed out") from e
            raise ProviderError(f"provider call failed: HTTP {e.code}") from e
        except Exception as e:  # noqa: BLE001 - the SDK also raises httpx errors; never leak a library error
            if "timeout" in type(e).__name__.lower():
                raise ProviderTimeout(f"no answer within {self._timeout_seconds}s") from e
            raise ProviderError(f"request failed: {type(e).__name__}") from e

        candidates = response.candidates or []
        if not candidates:
            # No candidate at all: the prompt itself was blocked.
            raise ProviderError("the response was blocked")
        candidate = candidates[0]
        reason = str(getattr(candidate.finish_reason, "name", candidate.finish_reason) or "")
        if reason == "MAX_TOKENS":
            raise ProviderTruncated(f"completion hit max_tokens={self._max_output_tokens}")
        if reason not in ("", "STOP"):
            raise ProviderError(f"the response was not completed ({reason.lower()})")
        text = response.text or ""
        if not text.strip():
            raise ProviderError("empty completion")
        return LlmResult(text=text, model=provenance_model(self._region, self._model))

    async def aclose(self) -> None:
        await self._client.aio.aclose()
