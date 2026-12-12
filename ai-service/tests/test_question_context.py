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
from ai_service import question_context as qc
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


# --- context.assistant -------------------------------------------------------------------------------------------------


def assistant_schema():
    schemas = yaml.safe_load(CONTRACT.read_text(encoding="utf-8"))["components"]["schemas"]
    return schemas["DraftRequest"]["properties"]["context"]["properties"]["assistant"]["properties"]


def test_the_assistant_limits_are_the_contracts():
    schema = assistant_schema()
    action = schema["actions"]["items"]["properties"]
    param = action["params"]["items"]["properties"]
    assert qc.MAX_ASSISTANT_ACTIONS == schema["actions"]["maxItems"]
    assert qc.MAX_ACTION_ID_CHARS == action["id"]["maxLength"]
    assert qc.MAX_ACTION_LABEL_CHARS == action["label"]["maxLength"]
    assert qc.MAX_ACTION_DESCRIPTION_CHARS == action["description"]["maxLength"]
    assert qc.MAX_ACTION_PARAMS == action["params"]["maxItems"]
    assert qc.MAX_PARAM_NAME_CHARS == param["name"]["maxLength"]
    assert list(qc.PARAM_TYPES) == param["type"]["enum"]
    assert qc.MAX_PARAM_DESCRIPTION_CHARS == param["description"]["maxLength"]
    assert qc.MAX_PARAM_VALUES == param["values"]["maxItems"]
    assert qc.MAX_PARAM_VALUE_CHARS == param["values"]["items"]["maxLength"]
    assert qc.MAX_ROUTE_CHARS == schema["page"]["properties"]["route"]["maxLength"]


def action(**overrides):
    return {"id": "create-asset", "label": "Registar", "description": "Adds an asset.", "params": [{"name": "name", "type": "string"}]} | overrides


def with_assistant(assistant):
    return {"untrusted": {"question": ["Q?"]}, "assistant": assistant}


@pytest.mark.parametrize(
    "assistant",
    [
        pytest.param("not an object", id="not-an-object"),
        pytest.param({"actions": [action()] * (qc.MAX_ASSISTANT_ACTIONS + 1)}, id="too-many-actions"),
        pytest.param({"actions": "create-asset"}, id="actions-not-a-list"),
        pytest.param({"actions": ["create-asset"]}, id="action-not-an-object"),
        pytest.param({"actions": [action(id="Create_Asset")]}, id="bad-id"),
        pytest.param({"actions": [action(id="a" * (qc.MAX_ACTION_ID_CHARS + 1))]}, id="id-too-long"),
        pytest.param({"actions": [action(label="x" * (qc.MAX_ACTION_LABEL_CHARS + 1))]}, id="label-too-long"),
        pytest.param({"actions": [action(description="x" * (qc.MAX_ACTION_DESCRIPTION_CHARS + 1))]}, id="description-too-long"),
        pytest.param({"actions": [{k: v for k, v in action().items() if k != "params"}]}, id="no-params"),
        pytest.param({"actions": [action(params=[{"name": "p", "type": "string"}] * (qc.MAX_ACTION_PARAMS + 1))]}, id="too-many-params"),
        pytest.param({"actions": [action(params=[{"name": "p", "type": "date"}])]}, id="unknown-param-type"),
        pytest.param({"actions": [action(params=[{"name": "p" * 41, "type": "string"}])]}, id="param-name-too-long"),
        pytest.param({"actions": [action(params=[{"name": "p", "type": "string", "personal": "yes"}])]}, id="personal-not-bool"),
        pytest.param({"actions": [action(params=[{"name": "p", "type": "enum", "values": ["a"] * (qc.MAX_PARAM_VALUES + 1)}])]}, id="too-many-values"),
        pytest.param({"actions": [action(params=[{"name": "p", "type": "enum", "values": ["a" * 61]}])]}, id="value-too-long"),
        pytest.param({"actions": [action(params=[{"name": "p", "type": "integer", "minimum": "1"}])]}, id="minimum-not-integer"),
        pytest.param({"actions": [action(params=[{"name": "p", "type": "string", "description": "d" * 201}])]}, id="param-description-too-long"),
        pytest.param({"canHandoff": "yes"}, id="can-handoff-not-bool"),
        pytest.param({"role": "admin"}, id="unknown-role"),
        pytest.param({"role": ["consultant"]}, id="role-not-a-text"),
        pytest.param({"area": "everywhere"}, id="unknown-area"),
        pytest.param({"page": {"route": "/" + "a" * qc.MAX_ROUTE_CHARS}}, id="route-too-long"),
        pytest.param({"page": "/org/x"}, id="page-not-an-object"),
    ],
)
def test_an_assistant_context_outside_the_limits_is_refused(assistant):
    with pytest.raises(InvalidContext):
        check_question_context(with_assistant(assistant))


def test_an_assistant_context_at_the_limits_is_accepted():
    full = action(
        id="a" * qc.MAX_ACTION_ID_CHARS,
        label="l" * qc.MAX_ACTION_LABEL_CHARS,
        description="d" * qc.MAX_ACTION_DESCRIPTION_CHARS,
        params=[
            {"name": "n" * qc.MAX_PARAM_NAME_CHARS, "type": "enum", "required": True, "personal": False,
             "description": "d" * qc.MAX_PARAM_DESCRIPTION_CHARS, "values": ["v" * qc.MAX_PARAM_VALUE_CHARS] * qc.MAX_PARAM_VALUES},
            {"name": "i", "type": "integer", "minimum": 1, "maximum": 5, "maxLength": 3},
        ] * (qc.MAX_ACTION_PARAMS // 2),
    )
    check_question_context(with_assistant({
        "actions": [full] * qc.MAX_ASSISTANT_ACTIONS,
        "canHandoff": True,
        "page": {"route": "/" * qc.MAX_ROUTE_CHARS},
    }))
    check_question_context(with_assistant({}))


@pytest.mark.parametrize("role", ["client", "technical", "consultant"])
def test_a_known_role_and_area_are_accepted(role):
    check_question_context(with_assistant({"role": role, "area": "portfolio" if role == "consultant" else "client"}))


def test_the_role_and_area_are_the_contracts():
    schema = assistant_schema()

    assert tuple(schema["role"]["enum"]) == qc.ASSISTANT_ROLES
    assert tuple(schema["area"]["enum"]) == qc.ASSISTANT_AREAS


def test_a_request_with_a_bad_assistant_context_is_422_before_the_model_is_called():
    from fastapi.testclient import TestClient
    from pydantic import SecretStr

    from ai_service.main import create_app
    from ai_service.providers.fake import FakeProvider

    provider = FakeProvider(text="x")
    with TestClient(create_app(provider=provider, service_token=SecretStr("t"))) as c:
        r = c.post("/v1/drafts", json={"task": "question", "context": with_assistant({"actions": "no"})},
                   headers={"Authorization": "Bearer t"})

    assert r.status_code == 422 and r.json()["code"] == "invalid_request"
    assert provider.calls == []
