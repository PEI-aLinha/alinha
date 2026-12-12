"""The core's side of the assistant's tool loop, played by the evaluation harness.

The real loop is Kotlin (AssistantAgent.kt). This module repeats what the AI Service can observe of it, so the service's
own code (agent.py: prompt, retrieval, answer checks, repair) is what gets measured: the request of every step, the limits
(4 model calls, the last one only to answer; 4 tool calls per step and 8 per question; an identical call answered from
the first), the result of each call (`ok`, `not_found`, `denied`, `invalid`, `limit`), the section a result is cited as
(`org:<tool-name with hyphens>`, numbered for later ones) and the `propose_*` tools with the core's checks of a proposal.
Canned results stand in for the plugins. Nothing here talks to a model.
"""

from __future__ import annotations

import json
from dataclasses import dataclass, field
from typing import Any, Callable

import eval_conversations as ec

MAX_MODEL_CALLS = 4
MAX_TOOL_CALLS = 8
MAX_CALLS_PER_STEP = 4
MAX_PROPOSALS = 3
MAX_FACTS = 30
MAX_LABEL_CHARS = 120
MAX_VALUE_CHARS = 300
DEFAULT_MAX_STRING = 200
PROPOSAL_PREFIX = "propose_"
# The first param of every propose tool of the portfolio assistant (ADR 0030).
CLIENT_PARAM: dict[str, Any] = {
    "name": "organization_id", "type": "string", "required": True, "maxLength": 36,
    "description": "The id of the client organization, exactly as the summary tool lists it.",
}
CLIENT_INVALID = "organization_id must be the id of one of the consultant's clients, exactly as clients_summary lists it"
PROPOSAL_SECTION = "org:proposal"
PROPOSAL_LABEL = "Proposta"
PROPOSAL_NOTE_LABEL = "Nota"
PROPOSAL_RECORDED = "proposal recorded; the person will confirm it on a card. Do not say it was done."
TURN_TIMEOUT_SECONDS = 60

Post = Callable[[dict[str, Any]], tuple[int, dict[str, Any]]]


@dataclass(frozen=True)
class ToolRun:
    """One call the model made and what the core answered: the status, never the result's facts."""

    name: str
    arguments: dict[str, Any]
    status: str
    section_id: str


@dataclass
class Transcript:
    """One run of a scenario: the final draft (or the error), every call and the proposals the core recorded."""

    draft: dict[str, Any] | None = None
    error: str = ""
    model_calls: int = 0
    tool_runs: list[ToolRun] = field(default_factory=list)
    proposals: list[dict[str, Any]] = field(default_factory=list)
    sections: dict[str, str] = field(default_factory=dict)  # section id -> tool, for the results that carried facts


# --- what the scenario file declares ----------------------------------------------------------------------------------------


def offered_tools(scenario: dict[str, Any], suite: Any) -> list[str]:
    """The read tools the core offers: names, with a toolset's name expanded, in the order given and each once."""
    names: list[str] = []
    for item in _as_list(scenario.get("tools")):
        names.extend(suite.toolsets.get(item, [item]))
    return list(dict.fromkeys(names))


def action_ids(scenario: dict[str, Any]) -> list[str]:
    return list(_as_list(scenario.get("actions")))


def propose_name(action_id: str) -> str:
    return PROPOSAL_PREFIX + action_id.replace("-", "_")


def _as_list(value: Any) -> list[Any]:
    return [] if value is None else value if isinstance(value, list) else [value]


def param_schema(param: dict[str, Any]) -> dict[str, Any]:
    """The JSON Schema of one param, as AssistantParams.schema builds it."""
    kind = param["type"]
    schema: dict[str, Any] = {"type": "integer" if kind == "integer" else "string"}
    if param.get("description"):
        schema["description"] = param["description"]
    if kind == "enum":
        schema["enum"] = list(param["values"])
    elif kind == "integer":
        for bound in ("minimum", "maximum"):
            if bound in param:
                schema[bound] = param[bound]
    else:
        schema["maxLength"] = param.get("maxLength", DEFAULT_MAX_STRING)
    return schema


def _object_schema(params: list[dict[str, Any]], required: list[str]) -> dict[str, Any]:
    return {
        "type": "object",
        "properties": {p["name"]: param_schema(p) for p in params},
        "required": required,
        "additionalProperties": False,
    }


def _fillable(action: dict[str, Any], param: dict[str, Any]) -> bool:
    """What the card lets the person fill in: a write's value that is not a record and not in the request's path."""
    return action["kind"] == "write" and "entity" not in param and "{" + param["name"] + "}" not in action.get("path", "")


def tool_definitions(scenario: dict[str, Any], suite: Any) -> list[dict[str, Any]]:
    """The `tools` of the request: the read tools, then one propose tool per offered operation."""
    definitions = []
    for name in offered_tools(scenario, suite):
        spec = suite.tools[name]
        params = [{"name": n, **p} for n, p in spec.get("params", {}).items()]
        required = [p["name"] for p in params if p.get("required")]
        definitions.append({"name": name, "description": spec["description"].strip(), "parameters": _object_schema(params, required)})
    for action_id in action_ids(scenario):
        action = suite.actions[action_id]
        required = [p["name"] for p in action["params"] if p.get("required") and not _fillable(action, p)]
        schema_params = list(action["params"])
        if scenario.get("area") == "portfolio":
            # The portfolio's propose tools take the client first (ADR 0030); the core checks it against the token's claim.
            schema_params = [CLIENT_PARAM, *schema_params]
            required = [CLIENT_PARAM["name"], *required]
        intro = (
            "Propose this operation in a card; nothing runs until the person confirms. "
            "Fill every parameter with a sensible value inferred from their words and the tool results; "
            "they can edit it in the card. "
        )
        definitions.append(
            {
                "name": propose_name(action_id),
                "description": intro + action["description"].strip(),
                "parameters": _object_schema(schema_params, required),
            }
        )
    return definitions


def build_context(scenario: dict[str, Any], suite: Any) -> dict[str, Any]:
    """`context` of the question as the core's tool loop sends it, with `assistant.role` when the scenario has one."""
    assistant: dict[str, Any] = {"actions": [_context_action(suite.actions[a], a) for a in action_ids(scenario)], "canHandoff": True}
    if scenario.get("role"):
        assistant["role"] = scenario["role"]
    if scenario.get("area"):
        assistant["area"] = scenario["area"]
    untrusted: dict[str, Any] = {"question": [ec.redact(scenario["question"])]}
    if scenario.get("org"):
        untrusted["organization"] = json.loads(json.dumps(scenario["org"]))
    return {"untrusted": untrusted, "assistant": assistant, "page": {"requirements": []}}


def _context_action(action: dict[str, Any], action_id: str) -> dict[str, Any]:
    params = []
    for p in action["params"]:
        shaped: dict[str, Any] = {"name": p["name"], "type": p["type"], "required": bool(p.get("required")), "personal": False}
        for key in ("description", "values", "minimum", "maximum", "maxLength"):
            if p.get(key) not in (None, "", []):
                shaped[key] = p[key]
        params.append(shaped)
    return {"id": action_id, "label": action["label"], "description": action["description"].strip(), "params": params}


# --- the checks of an argument ----------------------------------------------------------------------------------------------------


def written(value: Any) -> Any:
    """A model writes "nothing" as "" or "null" (AssistantParams.written)."""
    if isinstance(value, str) and (not value.strip() or value.strip().lower() == "null"):
        return None
    return value


def _read(param: dict[str, Any], value: Any) -> Any:
    value = written(value)
    if value is not None and param["type"] == "integer" and isinstance(value, str):
        stripped = value.strip()
        return int(stripped) if stripped.lstrip("-").isdigit() else value
    return value


def fits(param: dict[str, Any], value: Any) -> bool:
    """Whether ``value`` is what the param accepts; nothing is coerced."""
    kind = param["type"]
    if kind == "integer":
        return isinstance(value, int) and not isinstance(value, bool) and param.get("minimum", value) <= value <= param.get("maximum", value)
    if not isinstance(value, str):
        return False
    if kind == "enum":
        return value in param["values"]
    return len(value) <= param.get("maxLength", DEFAULT_MAX_STRING)


def expected(param: dict[str, Any]) -> str:
    """What the param accepts, as a phrase for the model: never a value it sent."""
    kind = param["type"]
    if kind == "enum":
        return "one of: " + ", ".join(param["values"])
    if kind == "integer":
        return f"a whole number from {param.get('minimum', 'any')} to {param.get('maximum', 'any')}"
    return f"text of at most {param.get('maxLength', DEFAULT_MAX_STRING)} characters"


# --- the core ----------------------------------------------------------------------------------------------------------------------


class Core:
    """The state of one question's turn: the limits, the results already given, the records shown and the proposals."""

    def __init__(self, scenario: dict[str, Any], suite: Any) -> None:
        self.scenario = scenario
        self.suite = suite
        self.read_tools = offered_tools(scenario, suite)
        self.actions = {propose_name(a): a for a in action_ids(scenario)}
        self.portfolio = scenario.get("area") == "portfolio"
        self.clients: set[str] = set(scenario.get("clients") or [])  # the token's claim, in a portfolio scenario
        self.tool_runs = 0
        self.runs: list[ToolRun] = []
        self.proposals: list[dict[str, Any]] = []
        self.sections: dict[str, str] = {}
        self._cache: dict[tuple[str, str], dict[str, Any]] = {}
        self._taken: set[str] = {s["id"] for s in scenario.get("org") or []}
        self._entities: list[dict[str, str]] = []
        self._recorded: dict[tuple[str, str, str], dict[str, Any]] = {}

    def run_calls(self, calls: list[dict[str, Any]]) -> list[dict[str, Any]]:
        """The results of one step's calls, in order, each shaped as AgentToolResult."""
        results = []
        for index, call in enumerate(calls):
            outcome = self._outcome(index, call["name"], call.get("arguments") or {})
            self.runs.append(ToolRun(call["name"], dict(call.get("arguments") or {}), outcome["status"], outcome["sectionId"]))
            if outcome["facts"] and outcome["status"] == "ok" and not outcome["sectionId"].startswith(PROPOSAL_SECTION):
                self.sections[outcome["sectionId"]] = call["name"]
            results.append({"callId": call["id"], **outcome})
        return results

    def _outcome(self, index: int, name: str, arguments: dict[str, Any]) -> dict[str, Any]:
        if name in self.actions:
            return self._propose(index, name, arguments)
        spec = self.suite.tools[name]
        if index >= MAX_CALLS_PER_STEP:
            return self._refused(name, spec, "limit")
        params = [{"name": n, **p} for n, p in spec.get("params", {}).items()]
        args = self._arguments(params, arguments)
        if args is None:
            return self._refused(name, spec, "invalid")  # the core says nothing more: the model must work out which argument
        key = (name, json.dumps(args, sort_keys=True))
        if key in self._cache:
            return self._cache[key]
        if self.tool_runs >= MAX_TOOL_CALLS:
            return self._refused(name, spec, "limit")
        self.tool_runs += 1
        result = self._canned(name, args)
        facts = [_fact(f["label"], f["value"]) for f in result.get("facts", [])][:MAX_FACTS]
        status = result.get("status") or ("ok" if facts else "not_found")
        status = "not_found" if status == "ok" and not facts else status
        outcome = self._refused(name, spec, status, facts if status == "ok" else [])
        if status == "ok":
            self._entities.extend(result.get("entities") or [])
        self._cache[key] = outcome
        return outcome

    def _arguments(self, params: list[dict[str, Any]], arguments: dict[str, Any]) -> dict[str, Any] | None:
        """The declared params only, each checked; None when a required one is missing or a given one does not fit."""
        args: dict[str, Any] = {}
        for param in params:
            value = _read(param, arguments.get(param["name"]))
            if value is None:
                if param.get("required"):
                    return None
                continue
            if not fits(param, value):
                return None
            args[param["name"]] = value
        return args

    def _canned(self, name: str, args: dict[str, Any]) -> dict[str, Any]:
        canned = (self.scenario.get("results") or {}).get(name)
        for entry in _as_list(canned):
            wanted = entry.get("when")
            if wanted is None or all(str(args.get(k, "")).casefold() == str(v).casefold() for k, v in wanted.items()):
                return entry
        return {"status": "not_found"}

    def _refused(self, name: str, spec: dict[str, Any], status: str, facts: list[dict[str, str]] | None = None) -> dict[str, Any]:
        return {
            "sectionId": self._section("org:" + name.replace("_", "-")),
            "label": spec["label"],
            "status": status,
            "facts": facts or [],
        }

    def _section(self, base: str) -> str:
        section, number = base, 2
        while section in self._taken:
            section, number = f"{base}-{number}", number + 1
        self._taken.add(section)
        return section

    # --- propose_* tools ------------------------------------------------------------------------------------------------------

    def _propose(self, index: int, name: str, arguments: dict[str, Any]) -> dict[str, Any]:
        if index >= MAX_CALLS_PER_STEP or self.tool_runs >= MAX_TOOL_CALLS:
            return self._proposed("limit", None)
        self.tool_runs += 1
        action_id = self.actions[name]
        action = self.suite.actions[action_id]
        client = arguments.get(CLIENT_PARAM["name"]) if self.portfolio else None
        if self.portfolio and (not isinstance(client, str) or client.strip() not in self.clients):
            return self._proposed("invalid", CLIENT_INVALID)  # the same answer whether or not such a client exists
        values: dict[str, Any] = {}
        labels: dict[str, str] = {}
        problems: list[str] = []
        for param in action["params"]:
            value = _read(param, arguments.get(param["name"]))
            if "entity" in param:
                if value is None and not param.get("required"):
                    continue
                record = self._referenced(param["entity"], value)
                if record is None:
                    problems.append(
                        f"param '{param['name']}' must be the id, or the exact name, of a {param['entity']} that a tool "
                        "returned in this conversation turn: look it up with a tool first, then propose again"
                    )
                    continue
                values[param["name"]], labels[param["name"]] = record["id"], record["label"]
            elif value is not None and fits(param, value):
                values[param["name"]] = value
            elif param.get("required") and not _fillable(action, param):
                problems.append(f"param '{param['name']}' is required and must be {expected(param)}")
            elif value is not None:
                problems.append(f"param '{param['name']}' is not valid: expected {expected(param)}")
        if problems:
            return self._proposed("invalid", "; ".join(problems))
        key = (client or "", action_id, self._subject(action, values))
        if key not in self._recorded and len(self._recorded) >= MAX_PROPOSALS:
            return self._proposed("invalid", f"at most {MAX_PROPOSALS} proposals per answer: do not propose more")
        self._recorded[key] = {"actionId": action_id, "params": values, "labels": labels, "organizationId": client}
        self.proposals = list(self._recorded.values())
        return self._proposed("ok", PROPOSAL_RECORDED)

    def _referenced(self, entity: str, value: Any) -> dict[str, str] | None:
        if not isinstance(value, str):
            return None
        named = value.strip()
        known = {e["id"]: e for e in self._entities if e["type"] == entity}
        if named in known:
            return known[named]
        matching = [e for e in known.values() if e["label"] == named]
        return matching[0] if len(matching) == 1 else None

    @staticmethod
    def _subject(action: dict[str, Any], values: dict[str, Any]) -> str:
        record = next((values[p["name"]] for p in action["params"] if "entity" in p and p["name"] in values), None)
        if record is not None and action.get("kind") == "write" and "{" in action.get("path", ""):
            return str(record)
        first = next((values[p["name"]] for p in action["params"] if p.get("required") and "entity" not in p and p["name"] in values), "")
        return str(first).strip().lower()

    def _proposed(self, status: str, note: str | None) -> dict[str, Any]:
        facts = [_fact(PROPOSAL_NOTE_LABEL, note)] if note and status != "limit" else []
        return {"sectionId": self._section(PROPOSAL_SECTION), "label": PROPOSAL_LABEL, "status": status, "facts": facts}


def _fact(label: str, value: str) -> dict[str, str]:
    return {"label": str(label)[:MAX_LABEL_CHARS], "value": str(value)[:MAX_VALUE_CHARS]}


# --- the loop -----------------------------------------------------------------------------------------------------------------------


def play(post: Post, scenario: dict[str, Any], suite: Any, *, timeout_seconds: int = TURN_TIMEOUT_SECONDS) -> Transcript:
    """Runs the scenario's question through POST /v1/agent/turns the way the core does, until a final answer."""
    context = build_context(scenario, suite)
    tools = tool_definitions(scenario, suite)
    core = Core(scenario, suite)
    transcript = Transcript()
    past: list[dict[str, Any]] = []
    for number in range(1, MAX_MODEL_CALLS + 1):
        must_answer = number == MAX_MODEL_CALLS
        body = {"task": "question", "context": context, "tools": tools, "steps": past, "finalOnly": must_answer, "timeoutSeconds": timeout_seconds}
        status, data = post(body)
        transcript.model_calls = number
        if status != 200:
            transcript.error = f"HTTP {status} {data.get('code', '')}".strip()
            break
        if data.get("kind") == "final":
            transcript.draft = data["draft"]
            break
        if must_answer:
            transcript.error = "asked for a tool when told to answer"
            break
        calls = data["toolCalls"]
        past.append(_past_step(data, calls, core.run_calls(calls)))
    transcript.tool_runs, transcript.proposals, transcript.sections = core.runs, core.proposals, core.sections
    return transcript


def _past_step(data: dict[str, Any], calls: list[dict[str, Any]], results: list[dict[str, Any]]) -> dict[str, Any]:
    step: dict[str, Any] = {"toolCalls": calls, "results": results}
    for key in ("text", "opaque"):
        if data.get(key) is not None:
            step[key] = data[key]
    return step
