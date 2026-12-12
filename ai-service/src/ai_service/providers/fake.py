"""Fake LLM provider for tests and local development. Never calls a real model."""

import asyncio
from collections.abc import Sequence
from typing import Any

from ai_service.providers.base import LlmResult, StepResult, ToolSpec, Turn, Usage


class FakeProvider:
    """Returns a fixed answer, or raises a given error, so tests can drive every path."""

    def __init__(
        self,
        *,
        text: str = "Fake draft.",
        model: str = "fake-model",
        error: Exception | None = None,
        delay_seconds: float = 0.0,
        steps: Sequence[StepResult] = (),
        usage: Usage | None = None,
    ) -> None:
        self._text = text
        self._model = model
        self._error = error
        self._delay_seconds = delay_seconds
        self._usage = usage  # reported by complete() and by the default step
        self.calls: list[tuple[str, str]] = []
        self.json_output: list[bool] = []
        # Scripted answers of step(), in order; once used up it answers with `text` and calls no tool.
        self._steps = iter(tuple(steps))
        self.step_calls: list[dict[str, Any]] = []

    async def complete(self, *, system: str, user: str, json_output: bool = False) -> LlmResult:
        self.calls.append((system, user))
        self.json_output.append(json_output)
        if self._delay_seconds:
            await asyncio.sleep(self._delay_seconds)
        if self._error is not None:
            raise self._error
        return LlmResult(text=self._text, model=self._model, usage=self._usage)

    async def step(
        self, *, system: str, turns: list[Turn], tools: list[ToolSpec], timeout: float, answer_only: bool = False
    ) -> StepResult:
        self.step_calls.append(
            {"system": system, "turns": list(turns), "tools": list(tools), "timeout": timeout, "answer_only": answer_only}
        )
        if self._delay_seconds:
            await asyncio.sleep(self._delay_seconds)
        if self._error is not None:
            raise self._error
        return next(self._steps, StepResult(text=self._text, tool_calls=(), model=self._model, usage=self._usage))

    async def aclose(self) -> None:
        pass  # nothing to close, but we need the method to satisfy the interface
