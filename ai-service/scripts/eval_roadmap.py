"""Evaluate the roadmap and explanation prompts on Rui's assessment, with the real LLM and knowledge base.

Run from ai-service/ with the service's configuration (LLM_PROVIDER=openai_compat, LLM_BASE_URL, LLM_MODEL, BAO_ADDR,
BAO_TOKEN for the LLM key; the index in knowledge/index):

    uv run python scripts/eval_roadmap.py [--save]

It sends eval/rui-componentes-agueda.json to the service in-process, as the AI Gateway would, for task "roadmap" and
task "explanation", and checks each answer against eval/rui-roadmap.expectations.yaml:

- the service accepted the answer (every action exactly once, ranks 1..n: ai_service.structured);
- roadmap: foundations near the top, dependencies in order (top, first_half, before);
- both: European Portuguese (no Brazilian words), acronyms explained, short sentences, legislation cited only from the
  knowledge base.

Prints the ranking and every failed check, writes the drafts to eval/out/ (not committed) with --save, and exits
with code 1 if any check fails. The checks are heuristics for a reviewer, not a grade: read the drafts too.
"""

from __future__ import annotations

import argparse
import json
import re
import secrets
import sys
from pathlib import Path
from typing import Any

import yaml

AI = Path(__file__).resolve().parents[1]
FIXTURE = AI / "eval" / "rui-componentes-agueda.json"
EXPECTATIONS = AI / "eval" / "rui-roadmap.expectations.yaml"
OUT = AI / "eval" / "out"  # fixed, inside the repository: the script never writes where an argument says
INDEX_CHUNKS = AI / "knowledge" / "index" / "chunks.jsonl"

_CITATION = re.compile(r"\[([^\[\]]+)\]")
_SENTENCE_END = re.compile(r"(?<=[.!?])\s+")
_WORD = re.compile(r"\w+")
_ACRONYM = re.compile(r"\b[A-Z][A-Z0-9]{1,6}\b")


def load_fixture(path: Path = FIXTURE) -> dict[str, Any]:
    return json.loads(path.read_text(encoding="utf-8"))


def load_expectations(path: Path = EXPECTATIONS) -> dict[str, Any]:
    return yaml.safe_load(path.read_text(encoding="utf-8"))


def knowledge_references(path: Path = INDEX_CHUNKS) -> set[str]:
    with path.open(encoding="utf-8") as f:
        return {json.loads(line)["reference"] for line in f}


def _prose(text: str) -> str:
    """The text without its bracketed citations: "art. 27.º" must not count as sentences or acronyms."""
    return _CITATION.sub("", text)


def sentences(text: str) -> list[str]:
    return [s for s in _SENTENCE_END.split(_prose(text).strip()) if _WORD.search(s)]


def check_order(items: list[dict[str, Any]], expected: dict[str, Any]) -> list[str]:
    """Failures of the roadmap's ranking against `top`, `first_half` and `before`."""
    rank = {item["actionId"]: item["rank"] for item in items}
    half = len(items) / 2
    failures = []
    for rule in expected.get("top", []):
        if rank[rule["action"]] > rule["within"]:
            failures.append(f"{rule['action']} is #{rank[rule['action']]}, expected within the first {rule['within']}")
    for action in expected.get("first_half", []):
        if rank[action] > half:
            failures.append(f"{action} is #{rank[action]}, expected in the first half (<= {half:g})")
    for first, then in expected.get("before", []):
        if rank[first] > rank[then]:
            failures.append(f"{first} (#{rank[first]}) should come before {then} (#{rank[then]})")
    return failures


def check_text(
    action_id: str,
    text: str,
    language: dict[str, Any],
    references: set[str],
    min_sentences: int = 1,
    max_sentences: int | None = None,
) -> list[str]:
    """Failures of one item's text: length, European Portuguese, acronyms and citations."""
    failures = []
    found = sentences(text)
    if len(found) < min_sentences or (max_sentences is not None and len(found) > max_sentences):
        failures.append(f"{action_id}: {len(found)} sentences, expected {min_sentences} to {max_sentences}")
    words = sum(len(_WORD.findall(s)) for s in found)
    if found and words / len(found) > language["max_average_words_per_sentence"]:
        failures.append(f"{action_id}: {words / len(found):.0f} words per sentence on average")

    prose = _prose(text)
    lowered = {w.casefold() for w in _WORD.findall(prose)}
    brazilian = sorted(lowered & {w.casefold() for w in language["brazilian_words"]})
    if brazilian:
        failures.append(f"{action_id}: Brazilian Portuguese {brazilian}")
    known = set(language["known_acronyms"])
    for acronym in sorted(set(_ACRONYM.findall(prose)) - known):
        explained = re.search(rf"\b{acronym}\s*\(|\(\s*{acronym}\s*\)", prose)
        if not explained:
            failures.append(f"{action_id}: acronym {acronym} not explained")

    cited = {part.strip() for group in _CITATION.findall(text) for part in group.split(";")}
    unknown = sorted(cited - references)
    if unknown:
        failures.append(f"{action_id}: cites references outside the knowledge base {unknown}")
    return failures


def check_draft(
    task: str, draft: dict[str, Any], fixture: dict[str, Any], expectations: dict[str, Any], references: set[str]
) -> list[str]:
    """Every failed check of one draft (the JSON body the service returned)."""
    items = draft.get("items")
    actions = [a["id"] for a in fixture["request"]["context"]["actions"]]
    if not isinstance(items, list) or sorted(i["actionId"] for i in items) != sorted(actions):
        return ["the draft does not have exactly one item per action"]

    language = expectations["language"]
    failures = []
    if task == "roadmap":
        rules = expectations["roadmap"]
        failures += check_order(items, rules)
        bounds = {"max_sentences": rules["max_sentences"]}
    else:
        rules = expectations["explanation"]
        bounds = {"min_sentences": rules["min_sentences"], "max_sentences": rules["max_sentences"]}
    for item in items:
        failures += check_text(item["actionId"], item["rationale"], language, references, **bounds)
    return failures


def report(task: str, draft: dict[str, Any], fixture: dict[str, Any], failures: list[str]) -> str:
    titles = {a["id"]: a["title"] for a in fixture["request"]["context"]["actions"]}
    lines = [f"== {task} ({draft.get('promptVersion')}, {draft.get('model')})"]
    for item in draft.get("items", []):
        position = f"{item['rank']:>2}." if item.get("rank") else " -"
        lines.append(f"{position} {item['actionId']:<10} {titles.get(item['actionId'], '?')}")
    lines += [f"   FAIL {f}" for f in failures] or ["   all checks passed"]
    return "\n".join(lines)


def run(save: bool) -> int:
    from fastapi.testclient import TestClient
    from pydantic import SecretStr

    from ai_service.main import create_app

    fixture = load_fixture()
    expectations = load_expectations()
    references = knowledge_references()
    token = secrets.token_urlsafe(32)  # in-process only: the service token from OpenBao is not needed
    failed = False
    with TestClient(create_app(service_token=SecretStr(token))) as client:
        for task in ("roadmap", "explanation"):
            body = {"task": task, "context": fixture["request"]["context"]}
            r = client.post("/v1/drafts", json=body, headers={"Authorization": f"Bearer {token}"})
            if r.status_code != 200:
                print(f"== {task}: HTTP {r.status_code} {r.json().get('code')}")
                failed = True
                continue
            draft = r.json()
            failures = check_draft(task, draft, fixture, expectations, references)
            failed = failed or bool(failures)
            print(report(task, draft, fixture, failures))
            if save:
                OUT.mkdir(parents=True, exist_ok=True)
                (OUT / f"rui-{task}.json").write_text(json.dumps(draft, ensure_ascii=False, indent=2), encoding="utf-8")
    return 1 if failed else 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--save", action="store_true", help="write the drafts to eval/out/ (JSON)")
    return run(parser.parse_args().save)


if __name__ == "__main__":
    sys.exit(main())
