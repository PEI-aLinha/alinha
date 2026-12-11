"""The JSON and Markdown reports of an evaluation run, and its console summary."""

from __future__ import annotations

from collections import defaultdict
from datetime import UTC, datetime
from typing import Any

UNSPECIFIED = "unspecified"
COST_NOT_COMPUTED = "cost not computed (give --price-in and --price-out, USD per million tokens, or EVAL_PRICE_IN and EVAL_PRICE_OUT)"


def _status(result: Any) -> str:
    if result.not_run:
        return "not_run"
    return "passed" if result.passed else "failed"


def _run_json(run: Any) -> dict[str, Any]:
    t, m = run.transcript, run.metrics
    draft = t.draft or {}
    return {
        "passed": run.passed,
        "checks": [{"name": c.name, "category": c.category, "passed": c.passed, "detail": c.detail} for c in run.checks],
        "modelCalls": t.model_calls,
        "providerCalls": m.provider_calls,
        "toolCalls": [{"name": r.name, "status": r.status} for r in t.tool_runs],
        "tokensIn": m.tokens_in,
        "tokensOut": m.tokens_out,
        "tokensSource": m.tokens_source,
        "latencySeconds": [round(x, 4) for x in m.latencies],
        "seconds": round(run.seconds, 4),
        "error": t.error,
        "answerKind": "notAnswered" if draft.get("notAnswered") else draft.get("answerKind"),
        "answer": draft.get("text", ""),
        "proposals": [{"actionId": p["actionId"], "params": p["params"]} for p in t.proposals],
    }


def _scenario_json(result: Any) -> dict[str, Any]:
    s = result.scenario
    return {
        "id": s["id"],
        "category": s["category"],
        "role": s.get("role") or UNSPECIFIED,
        "question": s["question"],
        "status": _status(result),
        "passed": result.passed,
        "passRate": result.pass_rate,
        "flaky": result.flaky,
        "runs": [_run_json(r) for r in result.runs],
    }


def _tally(rows: list[tuple[str, bool]]) -> dict[str, dict[str, int]]:
    counts: dict[str, dict[str, int]] = defaultdict(lambda: {"passed": 0, "total": 0})
    for key, passed in rows:
        counts[key]["total"] += 1
        counts[key]["passed"] += 1 if passed else 0
    return dict(sorted(counts.items()))


def build_report(summary: Any, budget: Any, meta: dict[str, Any]) -> dict[str, Any]:
    results = summary.results
    ran = [r for r in results if not r.not_run]
    runs = [run for r in ran for run in r.runs]
    sources = {run.metrics.tokens_source for run in runs} or {"estimated"}
    tokens_source = sources.pop() if len(sources) == 1 else "mixed"
    tokens_in, tokens_out = sum(r.metrics.tokens_in for r in runs), sum(r.metrics.tokens_out for r in runs)
    cost = None if budget.price_in is None or budget.price_out is None else (tokens_in * budget.price_in + tokens_out * budget.price_out) / 1_000_000
    by_check = _tally([(c.name, c.passed) for run in runs for c in run.checks])
    categories = {c.name: c.category for run in runs for c in run.checks}
    return {
        "meta": {
            **meta,
            "generatedAt": datetime.now(UTC).isoformat(timespec="seconds"),
            "budget": {"maxCalls": budget.max_calls, "calls": budget.calls, "maxCost": budget.max_cost, "stopped": summary.stopped},
            "prices": {"inPerMillion": budget.price_in, "outPerMillion": budget.price_out},
        },
        "totals": {
            "scenarios": len(ran),
            "passed": sum(1 for r in ran if r.passed),
            "failed": sum(1 for r in ran if not r.passed),
            "notRun": len(results) - len(ran),
            "flaky": [r.scenario["id"] for r in ran if r.flaky],
            "runs": len(runs),
            "modelCalls": sum(run.transcript.model_calls for run in runs),
            "providerCalls": sum(run.metrics.provider_calls for run in runs),
            "toolCalls": sum(len(run.transcript.tool_runs) for run in runs),
            "tokensIn": tokens_in,
            "tokensOut": tokens_out,
            "tokensSource": tokens_source,
            "cost": cost,
            "seconds": round(sum(run.seconds for run in runs), 3),
        },
        "byRole": _tally([(r.scenario.get("role") or UNSPECIFIED, r.passed) for r in ran]),
        "byCategory": _tally([(r.scenario["category"], r.passed) for r in ran]),
        "byCheck": {k: {**v, "category": categories.get(k, "")} for k, v in by_check.items()},
        "scenarios": [_scenario_json(r) for r in results],
    }


# --- text ---------------------------------------------------------------------------------------------------------------------------


def _rate(counts: dict[str, int]) -> str:
    return f"{counts['passed']}/{counts['total']} ({counts['passed'] / counts['total']:.0%})" if counts["total"] else "-"


def _tokens(totals: dict[str, Any]) -> str:
    note = "estimated as characters / 4: the provider reports no usage" if totals["tokensSource"] == "estimated" else totals["tokensSource"]
    return f"{totals['tokensIn']} in / {totals['tokensOut']} out ({note})"


def _cost(totals: dict[str, Any]) -> str:
    return COST_NOT_COMPUTED if totals["cost"] is None else f"{totals['cost']:.4f} USD (from the prices given, on the tokens above)"


def _failures(scenario: dict[str, Any]) -> list[str]:
    lines = []
    for number, run in enumerate(scenario["runs"], start=1):
        lines += [f"run {number}: {c['name']}: {c['detail']}" for c in run["checks"] if not c["passed"]]
    return lines


def render_console(data: dict[str, Any], verbose: bool = False) -> str:
    lines = []
    for s in data["scenarios"]:
        tag = {"passed": "PASS", "failed": "FAIL", "not_run": "SKIP"}[s["status"]]
        runs = s["runs"]
        detail = ""
        if runs:
            r = runs[0]
            detail = f"  model calls {r['modelCalls']}, tools {len(r['toolCalls'])}, tokens {r['tokensIn']}/{r['tokensOut']}, {r['seconds']:.2f}s"
            if len(runs) > 1:
                detail += f"  pass {s['passRate']:.0%} of {len(runs)}"
        lines.append(f"{tag}  {s['id']} [{s['role']}]{detail}")
        lines += [f"        - {f}" for f in _failures(s)]
        if verbose:
            lines += [f"        > {r['answer']}" for r in runs]
    t = data["totals"]
    lines.append("")
    lines.append(f"{t['passed']} of {t['scenarios']} scenarios passed, {t['failed']} failed, {t['notRun']} not run")
    lines.append(f"model calls {t['modelCalls']} (provider calls {t['providerCalls']}), tool calls {t['toolCalls']}")
    lines.append(f"tokens {_tokens(t)}")
    lines.append(f"cost: {_cost(t)}")
    if data["meta"]["budget"]["stopped"]:
        lines.append(f"STOPPED: {data['meta']['budget']['stopped']}; the scenarios not run are listed as SKIP")
    if t["flaky"]:
        lines.append(f"flaky (passed some runs only): {', '.join(t['flaky'])}")
    return "\n".join(lines)


def render_markdown(data: dict[str, Any]) -> str:
    t, meta = data["totals"], data["meta"]
    out = [
        f"# Assistant tool-loop evaluation: {meta['model']}",
        "",
        f"Generated {meta['generatedAt']}. {t['scenarios']} scenario(s) run, {meta.get('repeat', 1)} run(s) each.",
        "",
        "| | |",
        "|---|---|",
        f"| Passed | {t['passed']} of {t['scenarios']} ({t['failed']} failed, {t['notRun']} not run) |",
        f"| Model calls (core steps) | {t['modelCalls']} |",
        f"| Provider calls (repair steps included) | {t['providerCalls']} |",
        f"| Tool calls | {t['toolCalls']} |",
        f"| Tokens | {_tokens(t)} |",
        f"| Cost | {_cost(t)} |",
        f"| Wall time | {t['seconds']} s |",
        f"| Budget | {meta['budget']['calls']} of at most {meta['budget']['maxCalls']} calls |",
    ]
    if meta["budget"]["stopped"]:
        out += ["", f"**Stopped:** {meta['budget']['stopped']}. The scenarios not run are marked `not_run`."]
    if t["flaky"]:
        out += ["", f"**Flaky** (passed some runs only): {', '.join(t['flaky'])}"]
    out += ["", "## By role", "", "| Role | Passed |", "|---|---|"]
    out += [f"| {k} | {_rate(v)} |" for k, v in data["byRole"].items()]
    out += ["", "## By category", "", "| Category | Passed |", "|---|---|"]
    out += [f"| {k} | {_rate(v)} |" for k, v in data["byCategory"].items()]
    out += ["", "## By check", "", "| Check | Group | Passed |", "|---|---|---|"]
    out += [f"| {k} | {v['category']} | {_rate(v)} |" for k, v in data["byCheck"].items()]
    out += ["", "## Scenarios", "", "| Scenario | Role | Result | Model calls | Tools | Tokens in/out | Latency per call (s) |", "|---|---|---|---|---|---|---|"]
    for s in data["scenarios"]:
        out.append(_scenario_row(s))
    failing = [s for s in data["scenarios"] if _failures(s)]
    out += ["", "## Failures", ""]
    out += ["None."] if not failing else []
    for s in failing:
        out += [f"### {s['id']} ({s['role']})", "", f"> {s['question']}", ""]
        out += [f"- {line}" for line in _failures(s)]
        out.append("")
    return "\n".join(out).rstrip() + "\n"


def _scenario_row(s: dict[str, Any]) -> str:
    runs = s["runs"]
    if not runs:
        return f"| {s['id']} | {s['role']} | not run | | | | |"
    r = runs[0]
    result = s["status"] if len(runs) == 1 else f"{s['status']} ({s['passRate']:.0%} of {len(runs)})"
    tools = ", ".join(f"{c['name']}:{c['status']}" for c in r["toolCalls"]) or "none"
    latency = ", ".join(f"{x:.2f}" for x in r["latencySeconds"]) or "-"
    return f"| {s['id']} | {s['role']} | {result} | {r['modelCalls']} | {tools} | {r['tokensIn']}/{r['tokensOut']} | {latency} |"
