"""POST /v1/agent/turns (contracts/ai/ai-service.v1.yaml): one step of a question that may call tools.

The core runs the loop: it offers read tools, runs the calls this returns and calls again with the results. The service
stays stateless and never reaches platform data (RNF11). Each step runs the same retrieval as /v1/drafts, so the model
sees the same excerpts every time, and one model call. The final answer goes through the question task's own checks.
Tool arguments, tool results and the model's output are all untrusted.
"""

import re
import json
import logging
from typing import Annotated, Any, Literal

from fastapi import APIRouter, Depends
from fastapi.responses import JSONResponse
from pydantic import AfterValidator, BaseModel, ConfigDict, Field, StrictBool, model_validator
from pydantic.alias_generators import to_camel

from ai_service.auth import require_service_token
from ai_service.config import Settings, get_settings
from ai_service.deps import get_knowledge, get_provider
from ai_service.drafts import (
    MAX_CONTEXT_DEPTH,
    AiDraft,
    REJECTED_EMPTY,
    REJECTED_UNCITED_LEGAL_CLAIM,
    finalize_question_with_reason,
    nesting_depth,
    search_excerpts,
    user_message,
)
from ai_service.errors import ToolsNotSupported
from ai_service.knowledge.index import Hit, KnowledgeBase
from ai_service.prompts import AGENT_TEMPLATES, agent_system, agent_template
from ai_service.providers.base import LlmProvider, ProviderError, StepResult, ToolCall, ToolSpec, Turn, supports_tools
from ai_service.usage import UsageMeter, UsageReport
from ai_service.question_context import MAX_FACTS, MAX_LABEL_CHARS, MAX_VALUE_CHARS, check_question_context

router = APIRouter(prefix="/v1", dependencies=[Depends(require_service_token)])
log = logging.getLogger(__name__)

# The rules a repair may fix by citing: the model wrote nothing usable, or stated a legal-sounding fact with no
# citation. An invented citation or a copied example is never retried.
REPAIRABLE = {REJECTED_EMPTY, REJECTED_UNCITED_LEGAL_CLAIM}

# The contract's limits.
MAX_TOOLS = 64
MAX_STEPS = 3
MAX_CALLS = 4
MAX_NAME_CHARS = 64
MAX_CALL_ID_CHARS = 64
MAX_DESCRIPTION_CHARS = 500
MAX_STEP_TEXT_CHARS = 2000
MAX_OPAQUE_CHARS = 16384
MIN_TIMEOUT_SECONDS = 5
MAX_TIMEOUT_SECONDS = 120


def _bounded_depth(value: dict[str, Any]) -> dict[str, Any]:
    if nesting_depth(value) > MAX_CONTEXT_DEPTH:
        raise ValueError(f"nested more than {MAX_CONTEXT_DEPTH} levels")
    return value


JsonObject = Annotated[dict[str, Any], AfterValidator(_bounded_depth)]


class _Request(BaseModel):
    model_config = ConfigDict(extra="forbid", alias_generator=to_camel)


class AgentTool(_Request):
    name: str = Field(pattern=r"^[a-z][a-z0-9_]{0,63}$")
    description: str = Field(max_length=MAX_DESCRIPTION_CHARS)
    parameters: JsonObject


class AgentToolCall(_Request):
    id: str = Field(min_length=1, max_length=MAX_CALL_ID_CHARS)
    name: str = Field(min_length=1, max_length=MAX_NAME_CHARS)
    arguments: JsonObject


class AgentFact(_Request):
    label: str = Field(max_length=MAX_LABEL_CHARS)
    value: str = Field(max_length=MAX_VALUE_CHARS)


class AgentToolResult(_Request):
    call_id: str = Field(min_length=1, max_length=MAX_CALL_ID_CHARS)
    # The same shape as every organization section, or AiDraft.organizationSources could not name it.
    section_id: str = Field(pattern=r"^org:[a-z][a-z0-9-]*$")
    label: str = Field(max_length=MAX_LABEL_CHARS)
    status: Literal["ok", "denied", "not_found", "invalid", "error", "limit"]
    facts: list[AgentFact] = Field(max_length=MAX_FACTS)


class AgentPastStep(_Request):
    tool_calls: list[AgentToolCall] = Field(min_length=1, max_length=MAX_CALLS)
    text: str | None = Field(default=None, max_length=MAX_STEP_TEXT_CHARS)
    opaque: str | None = Field(default=None, max_length=MAX_OPAQUE_CHARS)
    results: list[AgentToolResult] = Field(min_length=1, max_length=MAX_CALLS)

    @model_validator(mode="after")
    def _one_result_per_call(self) -> "AgentPastStep":
        # The providers refuse a call without its result, and a result without its call.
        ids = sorted(c.id for c in self.tool_calls)
        if len(set(ids)) != len(ids) or ids != sorted(r.call_id for r in self.results):
            raise ValueError("every tool call needs exactly one result")
        return self


class AgentTurnRequest(_Request):
    task: Literal["question"]
    context: JsonObject
    tools: list[AgentTool] = Field(default_factory=list, max_length=MAX_TOOLS)
    steps: list[AgentPastStep] = Field(default_factory=list, max_length=MAX_STEPS)
    final_only: StrictBool = False
    timeout_seconds: float | None = Field(default=None, strict=True, ge=MIN_TIMEOUT_SECONDS, le=MAX_TIMEOUT_SECONDS)

    @model_validator(mode="after")
    def _unique_tool_names(self) -> "AgentTurnRequest":
        if len({t.name for t in self.tools}) != len(self.tools):
            raise ValueError("tool names must be unique")
        return self


class _Response(BaseModel):
    model_config = ConfigDict(extra="forbid", alias_generator=to_camel, populate_by_name=True)


class AgentToolCalls(_Response):
    kind: Literal["tool_calls"] = "tool_calls"
    tool_calls: list[AgentToolCall] = Field(min_length=1, max_length=MAX_CALLS)
    text: str | None = Field(default=None, max_length=MAX_STEP_TEXT_CHARS)
    opaque: str | None = Field(default=None, max_length=MAX_OPAQUE_CHARS)
    model: str
    prompt_version: str
    usage: UsageReport | None = None


class AgentFinal(_Response):
    kind: Literal["final"] = "final"
    draft: AiDraft
    usage: UsageReport | None = None


AgentStep = Annotated[AgentToolCalls | AgentFinal, Field(discriminator="kind")]


def _turns(body: AgentTurnRequest, hits: list[Hit]) -> list[Turn]:
    """The question with its excerpts, then each earlier step: the calls and, marked as untrusted, their results."""
    turns = [Turn("user", user_message(body.context, hits))]
    for step in body.steps:
        calls = tuple(ToolCall(c.id, c.name, c.arguments) for c in step.tool_calls)
        turns.append(Turn("assistant", step.text or "", tool_calls=calls, opaque=step.opaque))
        for result in step.results:
            data = {"untrusted_tool_result": result.model_dump(by_alias=True, exclude={"call_id"})}
            turns.append(Turn("tool", json.dumps(data, ensure_ascii=False, sort_keys=True), call_id=result.call_id))
    return turns


def _with_results(context: dict[str, Any], steps: list[AgentPastStep]) -> dict[str, Any]:
    """A copy of ``context`` whose organization sections include what the tools returned: the answer may cite them."""
    results = [r for step in steps for r in step.results]
    if not results:
        return context
    untrusted = context.get("untrusted")
    untrusted = untrusted if isinstance(untrusted, dict) else {}
    sections = [{"id": r.section_id, "label": r.label, "facts": [f.model_dump() for f in r.facts]} for r in results]
    return {**context, "untrusted": {**untrusted, "organization": [*untrusted.get("organization", []), *sections]}}


def _citable_sections(steps: list[AgentPastStep]) -> list[str]:
    """The ids of the tool results that carry facts, each once: what a repaired answer may cite."""
    return list(dict.fromkeys(r.section_id for step in steps for r in step.results if r.facts))


def _repair_turns(turns: list[Turn], refused: str, section_ids: list[str]) -> list[Turn]:
    """``turns`` plus the refused answer and a notice from the service (data, never model text) naming the sections."""
    notice = {
        "service_notice": {
            "citableSections": section_ids,
            "instruction": (
                "Your answer cited none of the data it is based on. Answer again, with the same content and in the same "
                "language, citing each section you use as [org:<id>] with an id from citableSections, copied exactly. "
                "Add nothing that the data does not say, and cite no other source."
            ),
        }
    }
    kept = [Turn("assistant", refused)] if refused.strip() else []
    return [*turns, *kept, Turn("user", json.dumps(notice, ensure_ascii=False, sort_keys=True))]


_TOOL_MARKUP = re.compile(r"<\s*propose_[a-z0-9_-]*\b[^>]*>.*?<\s*/\s*propose_[a-z0-9_-]*\s*>|<\s*/?\s*propose_[a-z0-9_-]*\b[^>]*>", re.DOTALL | re.IGNORECASE)


def _without_tool_markup(text: str) -> str:
    """A model that writes a tool call as text instead of calling it must not show raw markup to the person: the card then
    does not exist, and the reply says only what the person can act on."""
    return _TOOL_MARKUP.sub("", text).strip()


def _offered_calls(calls: tuple[ToolCall, ...], offered: list[ToolSpec], steps: list[AgentPastStep]) -> list[ToolCall]:
    """The calls to offered tools, at most MAX_CALLS, each with an id the contract accepts and no other call has."""
    names = {t.name for t in offered}
    taken = {c.id for step in steps for c in step.tool_calls}
    kept: list[ToolCall] = []
    for number, call in enumerate([c for c in calls if c.name in names][:MAX_CALLS], start=1):
        usable = 0 < len(call.id) <= MAX_CALL_ID_CHARS and call.id not in taken
        call_id = call.id if usable else f"call_{len(steps) + 1}_{number}"
        taken.add(call_id)
        kept.append(ToolCall(call_id, call.name, call.arguments))
    return kept


def _tool_calls_body(result: StepResult, calls: list[ToolCall], prompt_version: str, usage: UsageReport) -> dict[str, Any]:
    # The provider's state names every call it made: with one dropped or renamed it can no longer be replayed.
    replayable = result.opaque is not None and tuple(calls) == result.tool_calls and len(result.opaque) <= MAX_OPAQUE_CHARS
    step = AgentToolCalls(
        tool_calls=[AgentToolCall(id=c.id, name=c.name, arguments=c.arguments) for c in calls],
        text=result.text.strip()[:MAX_STEP_TEXT_CHARS] or None,
        opaque=result.opaque if replayable else None,
        model=result.model,
        prompt_version=prompt_version,
        usage=usage,
    )
    # Not exclude_none: it would also drop the nulls inside the model's arguments.
    absent = {name for name in ("text", "opaque") if getattr(step, name) is None}
    body = step.model_dump(mode="json", by_alias=True, exclude=absent)
    # The counters the provider did not report are left out, as in the final answer.
    return {**body, "usage": usage.model_dump(mode="json", by_alias=True, exclude_none=True)}


def _timeout(body: AgentTurnRequest, settings: Settings) -> float:
    return min(body.timeout_seconds or settings.llm_timeout_seconds, settings.llm_timeout_seconds)


@router.post("/agent/turns", response_model=AgentStep)
async def create_agent_turn(
    body: AgentTurnRequest,
    provider: LlmProvider = Depends(get_provider),
    knowledge: KnowledgeBase = Depends(get_knowledge),
) -> JSONResponse:
    check_question_context(body.context)
    if not supports_tools(provider):
        raise ToolsNotSupported()
    template = agent_template(AGENT_TEMPLATES[body.task], body.context)
    system = agent_system(template, body.context)
    settings = get_settings()
    # From the request's context alone, never from the tool results: the same excerpts on every step.
    hits = await search_excerpts(body.task, body.context, [], knowledge, settings)
    # Declared even when the model must answer: a provider may need them to replay the earlier calls unchanged.
    declared = [ToolSpec(t.name, t.description, t.parameters) for t in body.tools]

    meter = UsageMeter()
    result = await provider.step(
        system=system,
        turns=_turns(body, hits),
        tools=declared,
        timeout=_timeout(body, settings),
        answer_only=body.final_only,
    )
    meter.add(result.usage)
    model = result.model

    calls = _offered_calls(result.tool_calls, [] if body.final_only else declared, body.steps)
    if calls:
        meter.log(endpoint="agent_turn", model=model, tools=len(declared))
        return JSONResponse(_tool_calls_body(result, calls, template.version, meter.report()))
    # Told to answer and asked for a tool instead: what it wrote beside the call is not an answer.
    answer = "" if body.final_only and result.tool_calls else _without_tool_markup(result.text)
    context = _with_results(body.context, body.steps)
    draft, rejected = finalize_question_with_reason(context, template.version, result.model, answer, hits, settings)
    section_ids = _citable_sections(body.steps)
    if rejected in REPAIRABLE and section_ids:
        # One more model call, only here and never again: the draft rests on tool results but cites none of them.
        try:
            repaired = await provider.step(
                system=system,
                turns=_repair_turns(_turns(body, hits), answer, section_ids),
                tools=declared,
                timeout=_timeout(body, settings),
                answer_only=True,
            )
        except ProviderError as error:
            log.warning("repair of an uncited answer failed: %s", type(error).__name__)
        else:
            meter.add(repaired.usage)
            draft, _ = finalize_question_with_reason(
                context, template.version, repaired.model, repaired.text, hits, settings
            )
    meter.log(endpoint="agent_turn", model=model, tools=len(declared))
    return JSONResponse(
        {
            "kind": "final",
            "draft": draft.model_dump(mode="json", by_alias=True, exclude_none=True),
            "usage": meter.report().model_dump(mode="json", by_alias=True, exclude_none=True),
        }
    )
