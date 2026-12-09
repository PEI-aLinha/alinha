"""context.untrusted.history and .organization: the AI Service's limits are the contract's, and it enforces them."""

from pathlib import Path

import pytest
import yaml

from ai_service.question_context import (
    HISTORY_ROLES,
    MAX_FACTS,
    MAX_HISTORY_TURNS,
    MAX_LABEL_CHARS,
    MAX_TURN_CHARS,
    MAX_VALUE_CHARS,
    check_question_context,
)
from ai_service.structured import InvalidContext

CONTRACT = Path(__file__).resolve().parents[2] / "contracts" / "ai" / "ai-service.v1.yaml"


def untrusted_schema():
    schemas = yaml.safe_load(CONTRACT.read_text(encoding="utf-8"))["components"]["schemas"]
    return schemas["DraftRequest"]["properties"]["context"]["properties"]["untrusted"]["properties"]


def test_the_history_and_organization_limits_are_the_contracts():
    # The core tests its own constants against the same keywords (AiContractValidatorTest).
    schema = untrusted_schema()
    history, section = schema["history"], schema["organization"]["items"]["properties"]
    assert MAX_HISTORY_TURNS == history["maxItems"]
    assert MAX_TURN_CHARS == history["items"]["properties"]["text"]["maxLength"]
    assert list(HISTORY_ROLES) == history["items"]["properties"]["role"]["enum"]
    assert MAX_LABEL_CHARS == section["label"]["maxLength"]
    assert MAX_FACTS == section["facts"]["maxItems"]
    assert MAX_LABEL_CHARS == section["facts"]["items"]["properties"]["label"]["maxLength"]
    assert MAX_VALUE_CHARS == section["facts"]["items"]["properties"]["value"]["maxLength"]


def section(**overrides):
    return {"id": "org:risks", "label": "Riscos", "facts": [{"label": "Total", "value": "4"}], **overrides}


@pytest.mark.parametrize(
    "untrusted",
    [
        pytest.param({"history": [{"role": "user", "text": "a"}] * (MAX_HISTORY_TURNS + 1)}, id="too-many-turns"),
        pytest.param({"history": [{"role": "system", "text": "a"}]}, id="unknown-role"),
        pytest.param({"history": [{"role": "user", "text": "a" * (MAX_TURN_CHARS + 1)}]}, id="turn-too-long"),
        pytest.param({"organization": [section(id="risks")]}, id="bad-section-id"),
        pytest.param({"organization": [section(facts=[{"label": "a", "value": "b"}] * (MAX_FACTS + 1))]}, id="too-many-facts"),
        pytest.param({"organization": [section(facts=[{"label": "a", "value": "b" * (MAX_VALUE_CHARS + 1)}])]}, id="value-too-long"),
    ],
)
def test_a_question_context_outside_the_limits_is_refused(untrusted):
    with pytest.raises(InvalidContext):
        check_question_context({"untrusted": {"question": ["Q?"], **untrusted}})


def test_a_question_context_at_the_limits_is_accepted():
    turns = [{"role": "user", "text": "a" * MAX_TURN_CHARS}] * MAX_HISTORY_TURNS
    facts = [{"label": "a" * MAX_LABEL_CHARS, "value": "b" * MAX_VALUE_CHARS}] * MAX_FACTS
    check_question_context({"untrusted": {"question": ["Q?"], "history": turns, "organization": [section(facts=facts)]}})
