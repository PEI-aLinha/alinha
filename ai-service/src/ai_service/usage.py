"""What the model calls of one request cost: the usage object of the responses and one log line per request.

Counts only. The log line never holds a prompt, an answer, a tool argument or anything of the client's context.
"""

import logging
from time import perf_counter

from pydantic import BaseModel, ConfigDict
from pydantic.alias_generators import to_camel

from ai_service.providers.base import Usage

log = logging.getLogger("ai_service.usage")
# Uvicorn leaves the root logger at WARNING, so without this the line below would never be written. Only this logger
# is raised, with its own stderr handler: the rest of the service keeps the default level.
log.setLevel(logging.INFO)
if not log.handlers:
    _handler = logging.StreamHandler()
    _handler.setFormatter(logging.Formatter("%(levelname)s:     %(name)s: %(message)s"))
    log.addHandler(_handler)
    log.propagate = False


class UsageReport(BaseModel):
    """The `usage` object of the responses (contracts/ai/ai-service.v1.yaml). A counter the provider did not report is left out."""

    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True, extra="forbid")

    input_tokens: int | None = None
    output_tokens: int | None = None
    cache_read_tokens: int | None = None
    cache_write_tokens: int | None = None
    model_calls: int


class UsageMeter:
    """Adds up the model calls of one request and its wall-clock time."""

    def __init__(self) -> None:
        self._started = perf_counter()
        self._usage = Usage()
        self.calls = 0

    def add(self, usage: Usage | None) -> None:
        self.calls += 1
        self._usage = self._usage.plus(usage)

    @property
    def usage(self) -> Usage:
        return self._usage

    @property
    def latency_ms(self) -> int:
        return round((perf_counter() - self._started) * 1000)

    def report(self) -> UsageReport:
        u = self._usage
        return UsageReport(
            input_tokens=u.input_tokens,
            output_tokens=u.output_tokens,
            cache_read_tokens=u.cache_read_tokens,
            cache_write_tokens=u.cache_write_tokens,
            model_calls=self.calls,
        )

    def log(self, *, endpoint: str, model: str, tools: int) -> None:
        """One line, key=value, e.g. ``ai_usage endpoint=agent_turn model=m calls=2 input=900 ... cache_hit_ratio=0.62``."""
        u = self._usage
        ratio = u.cache_hit_ratio
        fields = {
            "endpoint": endpoint,
            "model": model,
            "calls": self.calls,
            "input": _show(u.input_tokens),
            "output": _show(u.output_tokens),
            "cache_read": _show(u.cache_read_tokens),
            "cache_write": _show(u.cache_write_tokens),
            "cache_hit_ratio": "n/a" if ratio is None else f"{ratio:.2f}",
            "tools": tools,
            "latency_ms": self.latency_ms,
        }
        log.info("ai_usage " + " ".join(f"{k}={v}" for k, v in fields.items()))


def _show(count: int | None) -> str:
    return "n/a" if count is None else str(count)
