"""Generic LLM provider interface.

The rest of the service only depends on this module, never on a concrete
adapter, so switching provider is a configuration change.
"""

from dataclasses import dataclass
from typing import Any, Literal, Protocol, TypeGuard


@dataclass(frozen=True)
class Usage:
    """Tokens one or more model calls consumed, as the provider reported them. None: not reported.

    ``input_tokens`` is the input that was neither read from nor written to the prompt cache (Anthropic's own
    meaning), so the whole prompt is input + cache_read + cache_write. Providers that count cached tokens inside
    their prompt total are normalised to this when they report both.
    """

    input_tokens: int | None = None
    output_tokens: int | None = None
    cache_read_tokens: int | None = None
    cache_write_tokens: int | None = None

    def plus(self, other: "Usage | None") -> "Usage":
        """The sum of two usages; a counter that neither reports stays None, one reported by either is summed."""
        if other is None:
            return self
        return Usage(
            *(_add(a, b) for a, b in (
                (self.input_tokens, other.input_tokens),
                (self.output_tokens, other.output_tokens),
                (self.cache_read_tokens, other.cache_read_tokens),
                (self.cache_write_tokens, other.cache_write_tokens),
            ))
        )

    @property
    def cache_hit_ratio(self) -> float | None:
        """Share of the prompt read from the cache, 0..1; None when the prompt size is not known."""
        if self.input_tokens is None and self.cache_read_tokens is None and self.cache_write_tokens is None:
            return None
        read = self.cache_read_tokens or 0
        total = (self.input_tokens or 0) + read + (self.cache_write_tokens or 0)
        return read / total if total else None


def _add(a: int | None, b: int | None) -> int | None:
    return None if a is None and b is None else (a or 0) + (b or 0)


@dataclass(frozen=True)
class LlmResult:
    """What a provider returns for one completion."""

    text: str
    model: str  # the model that actually answered, recorded as provenance (RNF14)
    usage: Usage | None = None


class ProviderError(Exception):
    """The provider failed or returned something unusable (maps to HTTP 502)."""


class ProviderTimeout(ProviderError):
    """The provider did not answer in time (maps to HTTP 504)."""


class ProviderTruncated(ProviderError):
    """The completion hit the output limit, so the draft is cut off (HTTP 502, draft_truncated).

    A separate code lets the AI Gateway shrink the context or raise LLM_MAX_OUTPUT_TOKENS
    instead of retrying the same request.
    """


class LlmProvider(Protocol):
    """Anything that can turn a system prompt plus user content into text."""

    async def complete(self, *, system: str, user: str, json_output: bool = False) -> LlmResult:
        """Run one completion.

        `system` holds our versioned instructions; `user` holds the redacted,
        untrusted context. Keeping them separate is what stops the context
        from being treated as instructions. With `json_output`, ask the provider
        for a JSON object (the answer is still checked: providers may ignore it).

        Raises ProviderTimeout or ProviderError, never a library-specific error.
        """
        ...

    async def aclose(self) -> None:
        """Close any resources (e.g. HTTP session) held by the provider."""
        ...


# --- tool calling (POST /v1/agent/turns): optional, a provider without step() only completes -------------------------


@dataclass(frozen=True)
class ToolSpec:
    """A tool offered to the model; ``parameters`` is the JSON Schema of its arguments."""

    name: str
    description: str
    parameters: dict[str, Any]


@dataclass(frozen=True)
class ToolCall:
    """A tool the model asks for. The arguments are model output: untrusted."""

    id: str
    name: str
    arguments: dict[str, Any]


@dataclass(frozen=True)
class Turn:
    """One message of the conversation: the data (user), what the model said (assistant) or one tool's result."""

    role: Literal["user", "assistant", "tool"]
    text: str = ""
    tool_calls: tuple[ToolCall, ...] = ()  # assistant
    call_id: str | None = None  # tool: the call it answers
    opaque: str | None = None  # assistant: the provider's own StepResult.opaque, echoed back


@dataclass(frozen=True)
class StepResult:
    """What one model call returned: tool calls to run, or (none) the answer in ``text``."""

    text: str
    tool_calls: tuple[ToolCall, ...]
    model: str
    # Provider state needed to replay this turn (Claude's thinking blocks). Only the provider reads it.
    opaque: str | None = None
    usage: Usage | None = None


class ToolCallingProvider(LlmProvider, Protocol):
    async def step(
        self, *, system: str, turns: list[Turn], tools: list[ToolSpec], timeout: float, answer_only: bool = False
    ) -> StepResult:
        """One model call over ``turns``, offering ``tools``, within ``timeout`` seconds.

        With ``answer_only``, or no tools, the model must answer: it may not call any.

        As in complete(), `system` holds our instructions and everything else is data. Raises ProviderTimeout,
        ProviderTruncated or ProviderError, never a library-specific error.
        """
        ...


def supports_tools(provider: LlmProvider) -> TypeGuard[ToolCallingProvider]:
    return callable(getattr(provider, "step", None))
