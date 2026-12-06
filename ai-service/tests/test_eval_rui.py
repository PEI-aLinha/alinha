"""The evaluation on Rui's assessment (scripts/eval_roadmap.py), without a real LLM.

The live run needs a model; here the fixture, the expectations and the checks themselves are tested, and the
hand-written reference answer goes through the real endpoint, so a change that breaks the evaluation fails in CI.
"""

import copy
import json
import re
from collections import defaultdict
from pathlib import Path

import pytest
import yaml
from fastapi.testclient import TestClient
from pydantic import SecretStr

from eval_roadmap import (
    check_draft,
    check_order,
    check_text,
    knowledge_references,
    load_expectations,
    load_fixture,
    report,
    sentences,
)
from fakes import contract_validator

from ai_service.main import create_app
from ai_service.providers.fake import FakeProvider
from ai_service.structured import actions_of

AI = Path(__file__).resolve().parents[1]
CATALOGUE = AI.parent / "frameworks" / "nis2-qnrcs" / "v1" / "catalogue.yaml"
DEMO_SEED = AI.parent / "backend" / "app" / "src" / "main" / "resources" / "db" / "demo" / "R__demo_assessment.sql"
# ('GR.CO-4-B-Q1', 'PARTIAL') in the seed's answers: a basic control's id and the answer.
_SEED_ANSWER = re.compile(r"\('([A-Z]{2}\.[A-Z]{2}-\d+-B)-Q\d+', '([A-Z]+)'\)")
REFERENCE = json.loads((AI / "eval" / "rui-roadmap.reference.json").read_text(encoding="utf-8"))
TOKEN = "test-service-token"

FIXTURE = load_fixture()
EXPECTATIONS = load_expectations()
REFERENCES = knowledge_references()
LANGUAGE = EXPECTATIONS["language"]
CONTEXT = FIXTURE["request"]["context"]
ACTION_IDS = [a["id"] for a in CONTEXT["actions"]]


def reference_draft() -> dict:
    """What the service returns for the reference answer."""
    with TestClient(create_app(provider=FakeProvider(text=json.dumps(REFERENCE)), service_token=SecretStr(TOKEN))) as c:
        r = c.post("/v1/drafts", json=FIXTURE["request"], headers={"Authorization": f"Bearer {TOKEN}"})
    assert r.status_code == 200, r.text
    return r.json()


# --- fixture and expectations ----------------------------------------------------------------------------------------


def test_fixture_is_a_valid_roadmap_request():
    contract_validator("DraftRequest").validate(FIXTURE["request"])
    assert FIXTURE["request"]["task"] == "roadmap"
    assert actions_of(CONTEXT) == CONTEXT["actions"]


def test_fixture_actions_are_basic_controls_of_the_catalogue_with_their_references():
    catalogue = yaml.safe_load(CATALOGUE.read_text(encoding="utf-8"))
    controls = {c["id"]: c for c in catalogue["controls"]}
    for action in CONTEXT["actions"]:
        control = controls[action["id"]]
        assert action["title"] == control["title"]
        assert action["level"] == control["level"] == "basic"
        assert action["status"] in {"gap", "partial"}
        assert action["reference"] in REFERENCES  # so the search and the citations can find it


def test_fixture_actions_are_the_gaps_and_partials_of_the_demo_seed():
    # derivedFrom's rule over the basic answers of R__demo_assessment.sql: the fixture must not drift from the seed.
    answers: dict[str, list[str]] = defaultdict(list)
    for control, value in _SEED_ANSWER.findall(DEMO_SEED.read_text(encoding="utf-8")):
        answers[control].append(value)

    def status(values: list[str]) -> str | None:
        if any(v in {"NO", "UNKNOWN"} for v in values):
            return "gap"
        return "partial" if "PARTIAL" in values else None

    expected = {control: status(values) for control, values in answers.items() if status(values)}
    assert {a["id"]: a["status"] for a in CONTEXT["actions"]} == expected


def test_expectations_name_only_actions_of_the_fixture():
    roadmap = EXPECTATIONS["roadmap"]
    named = [rule["action"] for rule in roadmap["top"]] + roadmap["first_half"]
    named += [action for pair in roadmap["before"] for action in pair]
    assert set(named) <= set(ACTION_IDS)


# --- the reference answer through the service ------------------------------------------------------------------------


def test_reference_answer_is_accepted_and_passes_every_check():
    draft = reference_draft()

    contract_validator("AiDraft").validate(draft)
    assert sorted(i["actionId"] for i in draft["items"]) == sorted(ACTION_IDS)
    assert check_draft("roadmap", draft, FIXTURE, EXPECTATIONS, REFERENCES) == []


def test_report_lists_the_ranking_and_the_failures():
    draft = reference_draft()

    text = report("roadmap", draft, FIXTURE, ["x falhou"])

    assert text.splitlines()[1] == " 1. ID.GA-1-B  Inventário de equipamentos"
    assert text.splitlines()[-1] == "   FAIL x falhou"
    assert report("roadmap", draft, FIXTURE, []).endswith("all checks passed")


# --- the checks catch what they are for ------------------------------------------------------------------------------


def ranked(*order: str) -> list[dict]:
    """Items ranked in the given order, then the remaining actions in fixture order."""
    rest = [a for a in ACTION_IDS if a not in order]
    return [{"actionId": a, "rank": n} for n, a in enumerate([*order, *rest], start=1)]


def test_order_check_passes_a_ranking_that_follows_the_criteria():
    good = ranked("ID.GA-1-B", "ID.GA-2-B", "GR.PP-1-B", "PR.SD-5-B", "PR.GA-3-B", "GR.PP-2-B")

    assert check_order(good, EXPECTATIONS["roadmap"]) == []


def test_order_check_flags_foundations_too_low_and_dependencies_reversed():
    items = ranked(*reversed(ACTION_IDS))  # the fixture order, upside down

    failures = check_order(items, EXPECTATIONS["roadmap"])

    assert any(f.startswith("ID.GA-1-B is #") and "first 7" in f for f in failures)
    assert any("first half" in f for f in failures)
    assert any(f.startswith("GR.PP-2-B (#21) should come before RS.GI-1-B (#") for f in failures)


@pytest.mark.parametrize(("text", "problem"), [
    pytest.param("Você deve guardar o arquivo.", "Brazilian Portuguese", id="brazilian"),
    pytest.param("Ative o MFA nas contas.", "acronym MFA not explained", id="acronym"),
    pytest.param("Ver a regra. [Lei 1/2099, art. 1.º]", "outside the knowledge base", id="unknown-citation"),
    pytest.param("Um. Dois. Três. Quatro. Cinco.", "5 sentences", id="too-long"),
    pytest.param(" ".join(["palavra"] * 30) + ".", "words per sentence", id="long-sentence"),
])
def test_text_check_flags(text, problem):
    failures = check_text("ID.GA-1-B", text, LANGUAGE, REFERENCES, max_sentences=4)

    assert any(problem in f for f in failures), failures


@pytest.mark.parametrize("text", [
    "Ative a autenticação com dois fatores (MFA). Protege as contas.",
    "Ative o MFA (autenticação com dois fatores) nas contas.",
    "A NIS2 e o RGPD aplicam-se à empresa.",
    "Cumpre a regra [Regulamento 756/2026, anexos I e III, ID.GA-1].",
])
def test_text_check_accepts(text):
    assert check_text("ID.GA-1-B", text, LANGUAGE, REFERENCES, max_sentences=4) == []


def test_citations_do_not_count_as_sentences():
    assert sentences("Proteger os dados [DL 125/2025, art. 27.º, n.º 1, al. b)]. Depois testar.") == [
        "Proteger os dados .",
        "Depois testar.",
    ]


def test_explanation_needs_at_least_two_sentences():
    draft = {"items": [{"actionId": a, "rationale": "Uma frase só."} for a in ACTION_IDS]}

    failures = check_draft("explanation", draft, FIXTURE, EXPECTATIONS, REFERENCES)

    assert len(failures) == len(ACTION_IDS)
    assert "1 sentences, expected 2 to 7" in failures[0]


def test_a_draft_without_every_action_fails_at_once():
    draft = copy.deepcopy(reference_draft())
    draft["items"].pop()

    assert check_draft("roadmap", draft, FIXTURE, EXPECTATIONS, REFERENCES) == [
        "the draft does not have exactly one item per action"
    ]
