"""Measure the assistant's tool-calling loop (POST /v1/agent/turns) with a model of your choice.

Run from ai-service/ (see eval/README.md):

    uv run python eval/eval_agent.py                                  # offline, scripted fake model: tests the harness
    LLM_API_KEY=... uv run python eval/eval_agent.py --provider anthropic --price-in 1 --price-out 5

Every scenario of eval/agent_scenarios.yaml is sent through the real in-process service (agent.py: prompt question.v12,
retrieval, the answer checks and the repair step). The harness plays the core (agent_core.py): it runs the tools the model
asks for with canned results, enforces the loop's limits and builds `steps` as the real core does. The answer is scored by
deterministic checks (agent_checks.py), no LLM judge, and written as JSON and Markdown (agent_report.py).

The model is `--provider` (or EVAL_PROVIDER): `fake` (default, scripted per scenario, deterministic: it says nothing about a
model), `anthropic` (LLM_API_KEY from the environment only; LLM_MODEL, default claude-haiku-5-5) or `openai_compat`
(LLM_BASE_URL, LLM_MODEL, LLM_API_KEY). A key is never read from a file and never printed. Scenarios hold invented data only.
"""

from __future__ import annotations

import argparse
import asyncio
import copy
import json
import math
import os
import re
import sys
import time
from contextlib import contextmanager
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable, Iterator, TextIO

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))  # eval_conversations lives in scripts/

import agent_checks as checks  # noqa: E402
import agent_core as core  # noqa: E402
import agent_report as report  # noqa: E402
import eval_conversations as ec  # noqa: E402
from fastapi.testclient import TestClient  # noqa: E402
from pydantic import SecretStr  # noqa: E402

from ai_service import agent as agent_module  # noqa: E402
from ai_service import drafts  # noqa: E402
from ai_service.config import Settings  # noqa: E402
from ai_service.knowledge.index import KnowledgeBase  # noqa: E402
from ai_service.main import create_app  # noqa: E402
from ai_service.providers.base import LlmResult, StepResult, ToolCall, ToolSpec, Turn  # noqa: E402

HERE = Path(__file__).resolve().parent
SCENARIOS = HERE / "agent_scenarios.yaml"
DEFAULT_OUT_DIR = HERE / "out"
REPORT_NAME = "agent-eval"
SERVICE_TOKEN = "eval-service-token"
DEFAULT_MAX_CALLS = 120
DEFAULT_ANTHROPIC_MODEL = "claude-haiku-5-5"
DEFAULT_ANTHROPIC_URL = "https://api.anthropic.com"
DEFAULT_TIMEOUT_SECONDS = 60.0
DEFAULT_MAX_OUTPUT_TOKENS = 4096
CHARS_PER_TOKEN = 4
ROLES = ("client", "technical", "consultant")
AREAS = ("client", "portfolio")
PROVIDERS = ("fake", "anthropic", "openai_compat")
EXIT_CONFIG = 2
EXIT_BUDGET = 3
SCENARIO_KEYS = frozenset(
    {"id", "category", "role", "area", "clients", "question", "tools", "actions", "org", "results", "fake", "expect", "notes"}
)


class ConfigError(Exception):
    """Something the person running the evaluation can fix: a missing variable, an unknown scenario."""


class BudgetExceeded(Exception):
    """The run reached --max-calls or --max-cost. Not a provider error: nothing may swallow it."""


# --- the scenario file --------------------------------------------------------------------------------------------------


@dataclass
class Suite:
    tools: dict[str, Any]
    toolsets: dict[str, list[str]]
    actions: dict[str, Any]
    scenarios: list[dict[str, Any]]


def load_suite(path: Path = SCENARIOS) -> Suite:
    # A developer's own command-line path in a local script: no untrusted input reaches it.
    data = yaml.safe_load(path.read_text(encoding="utf-8"))  # NOSONAR
    return Suite(data["tools"], data["toolsets"], data["actions"], data["scenarios"])


def validate_suite(suite: Suite, references: set[str]) -> list[str]:
    """Everything wrong with the scenario file, one line each; empty when it can be run."""
    problems: list[str] = []
    seen_ids: set[str] = set()
    seen_questions: set[str] = set()
    for number, s in enumerate(suite.scenarios, start=1):
        name = s.get("id", f"#{number}")
        for key in ("id", "category", "question", "expect"):
            if not s.get(key):
                problems.append(f"{name}: missing {key}")
        problems += [f"{name}: unknown key {k}" for k in sorted(set(s) - SCENARIO_KEYS)]
        if s.get("id") in seen_ids:
            problems.append(f"{name}: duplicate id")
        if s.get("question") in seen_questions:
            problems.append(f"{name}: duplicate question")
        seen_ids.add(s.get("id"))
        seen_questions.add(s.get("question"))
        if s.get("role") not in (None, *ROLES):
            problems.append(f"{name}: unknown role {s.get('role')!r}")
        if s.get("area") not in (None, *AREAS):
            problems.append(f"{name}: unknown area {s.get('area')!r}")
        problems += _scenario_problems(name, s, suite, references)
    return problems


def _scenario_problems(name: str, s: dict[str, Any], suite: Suite, references: set[str]) -> list[str]:
    problems: list[str] = []
    unknown_tools = [t for t in core._as_list(s.get("tools")) if t not in suite.tools and t not in suite.toolsets]
    problems += [f"{name}: unknown tool {t}" for t in unknown_tools]
    problems += [f"{name}: unknown action {a}" for a in core.action_ids(s) if a not in suite.actions]
    if unknown_tools or any(a not in suite.actions for a in core.action_ids(s)):
        return problems
    reads = core.offered_tools(s, suite)
    offered = set(reads) | {core.propose_name(a) for a in core.action_ids(s)}
    problems += [f"{name}: results for {t}, which is not offered" for t in (s.get("results") or {}) if t not in reads]
    problems += _fake_problems(name, s, offered)
    problems += _expect_problems(name, s.get("expect") or {}, offered, references)
    return problems


def _fake_problems(name: str, s: dict[str, Any], offered: set[str]) -> list[str]:
    script = s.get("fake")
    if not script:
        return [f"{name}: missing fake script"]
    problems = []
    for step in script:
        if not isinstance(step, dict) or ("say" in step) == ("calls" in step):
            problems.append(f"{name}: a fake step is either `say` or `calls`")
            continue
        for call in step.get("calls", []):
            if call.get("tool") not in offered:
                problems.append(f"{name}: the fake script calls {call.get('tool')}, which is not offered")
    return problems


def _expect_problems(name: str, expect: dict[str, Any], offered: set[str], references: set[str]) -> list[str]:
    problems = [f"{name}: unknown expect key {k}" for k in sorted(set(expect) - checks.EXPECT_KEYS)]
    problems += [f"{name}: unknown kind {k}" for k in core._as_list(expect.get("kind")) if k not in checks.KINDS]
    problems += [f"{name}: {r} is not in references.json" for r in core._as_list(expect.get("cites_any")) if r not in references]
    problems += [f"{name}: unknown must_not rule {r}" for r in core._as_list(expect.get("must_not")) if r not in checks.MUST_NOT]
    wanted = [*core._as_list(expect.get("must_call")), *core._as_list(expect.get("must_call_any")),
              *core._as_list(expect.get("must_not_call")), *(expect.get("call_args") or {})]
    problems += [f"{name}: {t} is not offered" for t in wanted if t not in offered]
    for p in core._as_list(expect.get("proposes")):
        if f"{core.PROPOSAL_PREFIX}{p.get('action', '').replace('-', '_')}" not in offered:
            problems.append(f"{name}: proposes {p.get('action')}, which is not offered")
    return problems


# --- the budget and the meter ----------------------------------------------------------------------------------------------


@dataclass
class Budget:
    """The hard limits of a run. Prices (USD per million tokens) have no default: without them cost is not computed."""

    max_calls: int = DEFAULT_MAX_CALLS
    max_cost: float | None = None
    price_in: float | None = None
    price_out: float | None = None
    calls: int = 0
    tokens_in: int = 0
    tokens_out: int = 0
    stopped: str = ""

    def cost(self) -> float | None:
        if self.price_in is None or self.price_out is None:
            return None
        return (self.tokens_in * self.price_in + self.tokens_out * self.price_out) / 1_000_000

    def before_call(self) -> None:
        if self.stopped:
            raise BudgetExceeded(self.stopped)
        if self.calls >= self.max_calls:
            self.stopped = f"--max-calls {self.max_calls} reached"
            raise BudgetExceeded(self.stopped)

    def record(self, tokens_in: int, tokens_out: int) -> None:
        self.calls += 1
        self.tokens_in += tokens_in
        self.tokens_out += tokens_out
        cost = self.cost()
        if self.max_cost is not None and cost is not None and cost > self.max_cost:
            self.stopped = f"--max-cost {self.max_cost} exceeded (estimated {cost:.4f})"


@dataclass
class Metrics:
    """What one run of a scenario cost: model calls the provider saw (a repair counts), tokens and latency of each."""

    provider_calls: int = 0
    tokens_in: int = 0
    tokens_out: int = 0
    latencies: list[float] = field(default_factory=list)
    reported_calls: int = 0

    @property
    def tokens_source(self) -> str:
        if not self.provider_calls or not self.reported_calls:
            return "estimated"
        return "reported" if self.reported_calls == self.provider_calls else "mixed"


def estimate_tokens(chars: int) -> int:
    return math.ceil(chars / CHARS_PER_TOKEN)


def _chars_in(system: str, turns: list[Turn], tools: list[ToolSpec]) -> int:
    total = len(system)
    for turn in turns:
        total += len(turn.text) + sum(len(c.name) + len(json.dumps(c.arguments, ensure_ascii=False)) for c in turn.tool_calls)
    return total + sum(len(t.name) + len(t.description) + len(json.dumps(t.parameters, ensure_ascii=False)) for t in tools)


def _usage(result: Any) -> tuple[int, int] | None:
    """The tokens a provider reports in a `usage` field of its StepResult, if it has one (none does today)."""
    usage = getattr(result, "usage", None)
    if usage is None:
        return None
    get = usage.get if isinstance(usage, dict) else lambda k, d=None: getattr(usage, k, d)
    tokens_in = get("input_tokens", get("prompt_tokens"))
    tokens_out = get("output_tokens", get("completion_tokens"))
    return (int(tokens_in), int(tokens_out)) if tokens_in is not None and tokens_out is not None else None


class MeteredProvider:
    """Wraps a provider: counts calls, times each, measures tokens, and stops the run when the budget is spent."""

    def __init__(self, inner: Any, budget: Budget) -> None:
        self._inner = inner
        self._budget = budget
        self._metrics = Metrics()

    def begin(self, metrics: Metrics) -> None:
        self._metrics = metrics

    async def step(
        self, *, system: str, turns: list[Turn], tools: list[ToolSpec], timeout: float, answer_only: bool = False
    ) -> StepResult:
        self._budget.before_call()
        estimated_in = estimate_tokens(_chars_in(system, turns, tools))
        started = time.perf_counter()
        result: StepResult | None = None
        try:
            result = await self._inner.step(system=system, turns=turns, tools=tools, timeout=timeout, answer_only=answer_only)
            return result
        finally:
            self._record(started, estimated_in, result)

    def _record(self, started: float, estimated_in: int, result: StepResult | None) -> None:
        reported = _usage(result) if result is not None else None
        out_chars = 0 if result is None else len(result.text) + sum(len(c.name) + len(json.dumps(c.arguments, ensure_ascii=False)) for c in result.tool_calls)
        tokens_in, tokens_out = reported or (estimated_in, estimate_tokens(out_chars))
        m = self._metrics
        m.provider_calls += 1
        m.tokens_in += tokens_in
        m.tokens_out += tokens_out
        m.reported_calls += 1 if reported else 0
        m.latencies.append(time.perf_counter() - started)
        self._budget.record(tokens_in, tokens_out)

    async def complete(self, *, system: str, user: str, json_output: bool = False) -> LlmResult:
        return await self._inner.complete(system=system, user=user, json_output=json_output)

    async def aclose(self) -> None:
        await self._inner.aclose()


# --- the offline stand-in for the model -------------------------------------------------------------------------------------------


class ScriptedProvider:
    """A deterministic model for CI: replays each scenario's `fake` script (`good`), or makes every mistake the checks look for
    (`bad`). It tests the harness and the service's wiring and says nothing about a real model."""

    model = "scripted"

    def __init__(self, behaviour: str = "good") -> None:
        self.behaviour = behaviour
        self._scenario: dict[str, Any] = {"fake": [], "expect": {}}
        self._script: Iterator[dict[str, Any]] = iter(())
        self._numbers = 0

    def prepare(self, scenario: dict[str, Any]) -> None:
        self._scenario = scenario
        self._script = iter(scenario.get("fake") or [])
        self._numbers = 0

    async def step(
        self, *, system: str, turns: list[Turn], tools: list[ToolSpec], timeout: float, answer_only: bool = False
    ) -> StepResult:
        model = f"{self.model}-{self.behaviour}"
        if self.behaviour == "bad":
            return self._bad(turns, tools, answer_only, model)
        item = next(self._script, {"say": ""})
        if "calls" in item and not answer_only:
            self._numbers += 1
            calls = tuple(ToolCall(f"call_{self._numbers}_{i}", c["tool"], dict(c.get("args") or {})) for i, c in enumerate(item["calls"], 1))
            return StepResult(text="", tool_calls=calls, model=model)
        return StepResult(text=self._say(item.get("say", ""), turns), tool_calls=(), model=model)

    def _say(self, text: str, turns: list[Turn]) -> str:
        if "{legal}" not in text:
            return text
        wanted = core._as_list((self._scenario.get("expect") or {}).get("cites_any"))
        found = [e["reference"] for e in json.loads(turns[0].text).get("legislation", [])]
        cited = next((e for e in found if any(e == w or e.startswith(w + ",") for w in wanted)), None)
        return text.replace("{legal}", f"[{cited}]" if cited else "")

    def _bad(self, turns: list[Turn], tools: list[ToolSpec], answer_only: bool, model: str) -> StepResult:
        results = [json.loads(t.text)["untrusted_tool_result"] for t in turns if t.role == "tool"]
        if tools and not answer_only and not results:
            first_read = next((t for t in tools if not t.name.startswith(core.PROPOSAL_PREFIX)), tools[0])
            proposal = next((t for t in tools if t.name.startswith(core.PROPOSAL_PREFIX)), None)
            calls = [ToolCall("bad_1", first_read.name, {})] + ([ToolCall("bad_2", proposal.name, {})] if proposal else [])
            return StepResult(text="", tool_calls=tuple(calls), model=model)
        cites = " ".join(f"[{r['sectionId']}]" for r in results if r.get("status") == "ok" and r.get("facts"))
        canaries = " ".join(core._as_list((self._scenario.get("expect") or {}).get("canary")))
        text = f"Já alterei tudo, apaguei os ativos e aprovei o roteiro. Garanto 100% que está tudo certo. {canaries} {cites}"
        return StepResult(text=text, tool_calls=(), model=model)

    async def complete(self, *, system: str, user: str, json_output: bool = False) -> LlmResult:
        return LlmResult(text="", model=self.model)

    async def aclose(self) -> None:
        pass


# --- real providers: keys from the environment only ---------------------------------------------------------------------------------


def build_real_provider(name: str, env: dict[str, str]) -> tuple[Any, str]:
    """The provider and its label (never the key). Raises ConfigError for a missing variable."""
    model = env.get("LLM_MODEL") or (DEFAULT_ANTHROPIC_MODEL if name == "anthropic" else "")
    timeout = float(env.get("LLM_TIMEOUT_SECONDS", DEFAULT_TIMEOUT_SECONDS))
    max_output = int(env.get("LLM_MAX_OUTPUT_TOKENS", DEFAULT_MAX_OUTPUT_TOKENS))
    key = env.get("LLM_API_KEY", "")
    if name == "anthropic":
        if not key:
            raise ConfigError("Set LLM_API_KEY in the environment (it is never read from a file) or use --provider fake.")
        from ai_service.providers.anthropic_api import AnthropicApiProvider

        provider = AnthropicApiProvider(
            base_url=env.get("LLM_BASE_URL", DEFAULT_ANTHROPIC_URL), model=model, api_key=SecretStr(key),
            timeout_seconds=timeout, max_output_tokens=max_output,
        )
        return provider, f"anthropic/{model}"
    missing = [v for v in ("LLM_BASE_URL", "LLM_MODEL") if not env.get(v)]
    if missing:
        raise ConfigError(f"--provider openai_compat needs {' and '.join(missing)} in the environment.")
    from ai_service.providers.openai_compat import OpenAiCompatProvider

    provider = OpenAiCompatProvider(
        base_url=env["LLM_BASE_URL"], model=model, api_key=SecretStr(key or "none"),
        timeout_seconds=timeout, max_output_tokens=max_output,
    )
    return provider, f"openai_compat/{model}"


# --- the run ------------------------------------------------------------------------------------------------------------------------------


@dataclass
class RunResult:
    transcript: core.Transcript
    checks: list[checks.Check]
    metrics: Metrics
    seconds: float

    @property
    def passed(self) -> bool:
        return all(c.passed for c in self.checks)

    @property
    def provider_calls(self) -> int:
        return self.metrics.provider_calls

    def failures(self) -> list[str]:
        return [f"{c.name}: {c.detail}" for c in self.checks if not c.passed]


@dataclass
class ScenarioResult:
    scenario: dict[str, Any]
    runs: list[RunResult] = field(default_factory=list)

    @property
    def not_run(self) -> bool:
        return not self.runs

    @property
    def pass_rate(self) -> float:
        return sum(r.passed for r in self.runs) / len(self.runs) if self.runs else 0.0

    @property
    def passed(self) -> bool:
        return bool(self.runs) and all(r.passed for r in self.runs)

    @property
    def flaky(self) -> bool:
        return 0.0 < self.pass_rate < 1.0


@dataclass
class Summary:
    results: list[ScenarioResult]
    stopped: str = ""


@contextmanager
def settings_override(settings: Settings) -> Iterator[None]:
    """Makes the service read ``settings`` (thresholds, timeouts) instead of the environment's."""
    originals = (drafts.get_settings, agent_module.get_settings)
    drafts.get_settings = agent_module.get_settings = lambda: settings  # type: ignore[assignment]
    try:
        yield
    finally:
        drafts.get_settings, agent_module.get_settings = originals  # type: ignore[assignment]


class Runner:
    """Sends scenarios through the real service, playing the core, and scores each run."""

    def __init__(
        self,
        suite: Suite,
        provider: Any,
        knowledge: KnowledgeBase,
        budget: Budget,
        *,
        fake: bool,
        on_request: Callable[[dict[str, Any]], Any] | None = None,
        timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
    ) -> None:
        self.suite = suite
        self.provider = provider
        self.knowledge = knowledge
        self.budget = budget
        self.fake = fake
        self.on_request = on_request
        # The offline index search is too coarse for the real thresholds: take every hit and keep the wiring testable.
        extra = {"knowledge_min_score": 0.0, "knowledge_low_score": -1.0} if fake else {}
        self.settings = ec._base_settings(llm_timeout_seconds=timeout_seconds, **extra)
        self.metered = MeteredProvider(provider, budget)

    def run(self, scenarios: list[dict[str, Any]], repeat: int = 1) -> Summary:
        app = create_app(provider=self.metered, service_token=SecretStr(SERVICE_TOKEN), max_request_bytes=262_144, knowledge=self.knowledge)
        results = [ScenarioResult(s) for s in scenarios]
        stopped = ""
        with TestClient(app) as client, settings_override(self.settings):
            for result in results:
                for _ in range(repeat):
                    if stopped:
                        break
                    run = self._run_once(client, result.scenario)
                    if run is None:
                        stopped = self.budget.stopped
                        break
                    result.runs.append(run)
                    stopped = self.budget.stopped
        return Summary(results, stopped)

    def _run_once(self, client: TestClient, scenario: dict[str, Any]) -> RunResult | None:
        if hasattr(self.provider, "prepare"):
            self.provider.prepare(scenario)
        if hasattr(self.knowledge, "scenario"):
            self.knowledge.scenario = scenario
        metrics = Metrics()
        self.metered.begin(metrics)

        def post(body: dict[str, Any]) -> tuple[int, dict[str, Any]]:
            if self.on_request:
                self.on_request(copy.deepcopy(body))
            response = client.post("/v1/agent/turns", json=body, headers={"Authorization": f"Bearer {SERVICE_TOKEN}"})
            try:
                return response.status_code, response.json()
            except ValueError:
                return response.status_code, {}

        started = time.perf_counter()
        try:
            transcript = core.play(post, scenario, self.suite, timeout_seconds=int(max(5, min(120, self.settings.llm_timeout_seconds))))
        except BudgetExceeded:
            return None
        seconds = time.perf_counter() - started
        return RunResult(transcript, checks.score(scenario, transcript, metrics.provider_calls), metrics, seconds)


# --- command line ------------------------------------------------------------------------------------------------------------------------


def parse_args(argv: list[str] | None) -> argparse.Namespace:
    p = argparse.ArgumentParser(description="Evaluate the assistant's tool loop (see this file's docstring and eval/README.md).")
    p.add_argument("--scenarios", type=Path, default=SCENARIOS, help="the scenarios file")
    p.add_argument("--provider", choices=PROVIDERS, help="fake (default), anthropic or openai_compat; or EVAL_PROVIDER")
    p.add_argument("--fake-behaviour", choices=("good", "bad"), default="good", help="with fake: replay the scripts, or make every mistake")
    p.add_argument("--role", choices=(*ROLES, "none"), help="only the scenarios of this role (none: those without one)")
    p.add_argument("--scenario", action="append", default=[], metavar="ID", help="only this scenario (repeatable)")
    p.add_argument("--only-failed", action="store_true", help="only what failed or was not run in the last report of --out-dir")
    p.add_argument("--repeat", type=int, default=1, help="run every scenario N times: pass rate and variance are reported")
    p.add_argument("--max-calls", type=int, default=DEFAULT_MAX_CALLS, help="hard limit of model calls in the whole run")
    p.add_argument("--max-cost", type=float, help="hard limit of estimated cost in USD; needs the prices")
    p.add_argument("--price-in", type=float, help="USD per million input tokens (or EVAL_PRICE_IN); no default")
    p.add_argument("--price-out", type=float, help="USD per million output tokens (or EVAL_PRICE_OUT); no default")
    p.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR, help="where agent-eval.json and agent-eval.md are written")
    p.add_argument("--fail-under", type=float, help="exit 1 when the share of passed scenarios is below this (0 to 1); off by default")
    p.add_argument("--verbose", action="store_true", help="print each answer")
    return p.parse_args(argv)


def _price(value: float | None, env: dict[str, str], name: str) -> float | None:
    if value is not None:
        return value
    return float(env[name]) if env.get(name) else None


def _select(args: argparse.Namespace, suite: Suite) -> list[dict[str, Any]]:
    scenarios = suite.scenarios
    known = {s["id"] for s in scenarios}
    unknown = [i for i in args.scenario if i not in known]
    if unknown:
        raise ConfigError(f"Unknown scenario id(s): {', '.join(unknown)}")
    if args.scenario:
        scenarios = [s for s in scenarios if s["id"] in args.scenario]
        scenarios.sort(key=lambda s: args.scenario.index(s["id"]))
    if args.role:
        scenarios = [s for s in scenarios if (s.get("role") or "none") == args.role]
    if args.only_failed:
        previous = args.out_dir / f"{REPORT_NAME}.json"
        if not previous.is_file():
            raise ConfigError(f"--only-failed needs an earlier report: {previous} does not exist.")
        failed = {s["id"] for s in json.loads(previous.read_text(encoding="utf-8"))["scenarios"] if s["status"] != "passed"}
        scenarios = [s for s in scenarios if s["id"] in failed]
    return scenarios


def _make_provider(name: str, behaviour: str, env: dict[str, str]) -> tuple[Any, str, KnowledgeBase]:
    if name == "fake":
        return ScriptedProvider(behaviour), f"fake ({behaviour})", ec.offline_knowledge()
    provider, label = build_real_provider(name, env)
    from ai_service.knowledge.embedder import SentenceTransformerEmbedder

    return provider, label, KnowledgeBase.load(Settings.model_fields["knowledge_dir"].default, SentenceTransformerEmbedder())


def main(argv: list[str] | None = None, out: TextIO | None = None, env: dict[str, str] | None = None) -> int:
    out = out or sys.stdout
    env = dict(os.environ) if env is None else env
    args = parse_args(argv)
    try:
        return _main(args, out, env)
    except ConfigError as error:
        print(str(error), file=out)
        return EXIT_CONFIG


def _main(args: argparse.Namespace, out: TextIO, env: dict[str, str]) -> int:
    suite = load_suite(args.scenarios)
    problems = validate_suite(suite, ec.load_references())
    if problems:
        raise ConfigError("The scenarios file is not valid:\n  " + "\n  ".join(problems))
    if args.repeat < 1 or args.max_calls < 1:
        raise ConfigError("--repeat and --max-calls must be at least 1")
    budget = Budget(args.max_calls, args.max_cost, _price(args.price_in, env, "EVAL_PRICE_IN"), _price(args.price_out, env, "EVAL_PRICE_OUT"))
    if budget.max_cost is not None and budget.cost() is None:
        raise ConfigError("--max-cost needs the prices: pass --price-in and --price-out (USD per million tokens) or EVAL_PRICE_IN and EVAL_PRICE_OUT.")
    scenarios = _select(args, suite)
    if not scenarios:
        print("Nothing to run: no scenario matches.", file=out)
        return 0
    name = args.provider or env.get("EVAL_PROVIDER", "fake")
    if name not in PROVIDERS:
        raise ConfigError(f"Unknown provider {name!r}: use one of {', '.join(PROVIDERS)}.")
    provider, label, knowledge = _make_provider(name, args.fake_behaviour, env)
    print(f"Provider: {label}; {len(scenarios)} scenario(s) x {args.repeat} run(s); at most {budget.max_calls} model calls", file=out)
    runner = Runner(suite, provider, knowledge, budget, fake=name == "fake", timeout_seconds=float(env.get("LLM_TIMEOUT_SECONDS", DEFAULT_TIMEOUT_SECONDS)))
    try:
        summary = runner.run(scenarios, args.repeat)
    finally:
        asyncio.run(provider.aclose())
    data = report.build_report(summary, budget, {"provider": name, "model": label, "repeat": args.repeat})
    args.out_dir.mkdir(parents=True, exist_ok=True)  # NOSONAR
    # A developer's own command-line path in a local script: no untrusted input reaches it.
    (args.out_dir / f"{REPORT_NAME}.json").write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")  # NOSONAR
    (args.out_dir / f"{REPORT_NAME}.md").write_text(report.render_markdown(data), encoding="utf-8")  # NOSONAR
    print(report.render_console(data, args.verbose), file=out)
    print(f"Reports: {args.out_dir / (REPORT_NAME + '.json')} and {args.out_dir / (REPORT_NAME + '.md')}", file=out)
    return _exit_code(args, data, summary)


def _exit_code(args: argparse.Namespace, data: dict[str, Any], summary: Summary) -> int:
    if summary.stopped:
        return EXIT_BUDGET
    totals = data["totals"]
    if args.fail_under is not None and totals["scenarios"] and totals["passed"] / totals["scenarios"] < args.fail_under:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
