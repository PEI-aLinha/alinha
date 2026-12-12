"""The limits of a question's client data (context.untrusted.history and .organization), as the contract declares them.

context.assistant (the operations the assistant may propose, the page's route) is checked the same way.
The core sends within them (QuestionContextBuilder, OrganizationContextCollector); a request outside them is refused
before the search and the model (HTTP 422 invalid_request). Both sides test their constants against the contract.
"""

import re
from typing import Any

from ai_service.structured import InvalidContext

MAX_HISTORY_TURNS = 10
MAX_TURN_CHARS = 1000
HISTORY_ROLES = ("user", "assistant")
MAX_FACTS = 30
MAX_LABEL_CHARS = 120
MAX_VALUE_CHARS = 300
_SECTION_ID = re.compile(r"^org:[a-z][a-z0-9-]*$")

# context.assistant (contract DraftRequest.context.assistant)
MAX_ASSISTANT_ACTIONS = 40
MAX_ACTION_PARAMS = 12
MAX_ACTION_ID_CHARS = 64
MAX_ACTION_LABEL_CHARS = 120
MAX_ACTION_DESCRIPTION_CHARS = 400
MAX_PARAM_NAME_CHARS = 40
MAX_PARAM_DESCRIPTION_CHARS = 200
MAX_PARAM_VALUES = 30
MAX_PARAM_VALUE_CHARS = 60
MAX_ROUTE_CHARS = 200
PARAM_TYPES = ("string", "integer", "enum")
# context.assistant.role / area (contract): who is asking, derived by the core from the caller's permissions.
ASSISTANT_ROLES = ("client", "technical", "consultant")
ASSISTANT_AREAS = ("client", "portfolio")
_ACTION_ID = re.compile(r"^[a-z][a-z0-9-]*$")


def check_question_context(context: dict[str, Any]) -> None:
    """Raises InvalidContext when history or organization break the contract. Messages never echo the data."""
    check_assistant_context(context)
    untrusted = context.get("untrusted")
    if not isinstance(untrusted, dict):
        return
    if "history" in untrusted:
        _check_history(untrusted["history"])
    if "organization" in untrusted:
        _check_organization(untrusted["organization"])


def check_assistant_context(context: dict[str, Any]) -> None:
    """Raises InvalidContext when context.assistant breaks the contract. Messages never echo the data."""
    if "assistant" not in context:
        return
    assistant = context["assistant"]
    if not isinstance(assistant, dict):
        raise InvalidContext("context.assistant must be an object")
    if "actions" in assistant:
        _check_actions(assistant["actions"])
    if "canHandoff" in assistant and not isinstance(assistant["canHandoff"], bool):
        raise InvalidContext("context.assistant.canHandoff must be a boolean")
    for key, allowed in (("role", ASSISTANT_ROLES), ("area", ASSISTANT_AREAS)):
        if key in assistant and assistant[key] not in allowed:
            raise InvalidContext(f"context.assistant.{key} must be one of {', '.join(allowed)}")
    if "page" in assistant:
        page = assistant["page"]
        if not isinstance(page, dict) or ("route" in page and not _text(page["route"], MAX_ROUTE_CHARS)):
            raise InvalidContext(f"context.assistant.page.route must be a text of at most {MAX_ROUTE_CHARS} characters")


def _check_actions(actions: Any) -> None:
    if not isinstance(actions, list) or len(actions) > MAX_ASSISTANT_ACTIONS:
        raise InvalidContext(f"context.assistant.actions must be a list of at most {MAX_ASSISTANT_ACTIONS} actions")
    for action in actions:
        if not isinstance(action, dict):
            raise InvalidContext("every assistant action must be an object")
        action_id = action.get("id")
        if not isinstance(action_id, str) or len(action_id) > MAX_ACTION_ID_CHARS or not _ACTION_ID.match(action_id):
            raise InvalidContext(f"every assistant action needs an id like create-asset, of at most {MAX_ACTION_ID_CHARS} characters")
        if not _text(action.get("label"), MAX_ACTION_LABEL_CHARS):
            raise InvalidContext(f"every assistant action needs a label of at most {MAX_ACTION_LABEL_CHARS} characters")
        if not _text(action.get("description"), MAX_ACTION_DESCRIPTION_CHARS):
            raise InvalidContext(
                f"every assistant action needs a description of at most {MAX_ACTION_DESCRIPTION_CHARS} characters"
            )
        params = action.get("params")
        if not isinstance(params, list) or len(params) > MAX_ACTION_PARAMS:
            raise InvalidContext(f"every assistant action needs a list of at most {MAX_ACTION_PARAMS} params")
        for param in params:
            _check_param(param)


def _check_param(param: Any) -> None:
    if not isinstance(param, dict) or not _text(param.get("name"), MAX_PARAM_NAME_CHARS) or param.get("type") not in PARAM_TYPES:
        raise InvalidContext(
            f"every assistant param needs a name of at most {MAX_PARAM_NAME_CHARS} characters and a type: string, integer or enum"
        )
    for flag in ("required", "personal"):
        if flag in param and not isinstance(param[flag], bool):
            raise InvalidContext(f"assistant param {flag} must be a boolean")
    if "description" in param and not _text(param["description"], MAX_PARAM_DESCRIPTION_CHARS):
        raise InvalidContext(f"an assistant param description has at most {MAX_PARAM_DESCRIPTION_CHARS} characters")
    if "values" in param:
        values = param["values"]
        if not isinstance(values, list) or len(values) > MAX_PARAM_VALUES or not all(
            _text(v, MAX_PARAM_VALUE_CHARS) for v in values
        ):
            raise InvalidContext(
                f"assistant param values are at most {MAX_PARAM_VALUES} texts of at most {MAX_PARAM_VALUE_CHARS} characters"
            )
    for bound in ("minimum", "maximum", "maxLength"):
        if bound in param and (isinstance(param[bound], bool) or not isinstance(param[bound], int)):
            raise InvalidContext(f"assistant param {bound} must be an integer")


def _check_history(history: Any) -> None:
    if not isinstance(history, list) or len(history) > MAX_HISTORY_TURNS:
        raise InvalidContext(f"context.untrusted.history must be a list of at most {MAX_HISTORY_TURNS} turns")
    for turn in history:
        if not isinstance(turn, dict) or turn.get("role") not in HISTORY_ROLES:
            raise InvalidContext("every history turn needs a role: user or assistant")
        if not _text(turn.get("text"), MAX_TURN_CHARS):
            raise InvalidContext(f"every history turn needs a text of at most {MAX_TURN_CHARS} characters")


def _check_organization(sections: Any) -> None:
    if not isinstance(sections, list):
        raise InvalidContext("context.untrusted.organization must be a list")
    for section in sections:
        if not isinstance(section, dict) or not isinstance(section.get("id"), str) or not _SECTION_ID.match(section["id"]):
            raise InvalidContext("every organization section needs an id org:<section>")
        if not _text(section.get("label"), MAX_LABEL_CHARS):
            raise InvalidContext(f"every organization section needs a label of at most {MAX_LABEL_CHARS} characters")
        facts = section.get("facts")
        if not isinstance(facts, list) or len(facts) > MAX_FACTS:
            raise InvalidContext(f"every organization section needs at most {MAX_FACTS} facts")
        for fact in facts:
            if not isinstance(fact, dict) or not _text(fact.get("label"), MAX_LABEL_CHARS) or not _text(
                fact.get("value"), MAX_VALUE_CHARS
            ):
                raise InvalidContext(
                    f"every fact needs a label of at most {MAX_LABEL_CHARS} and a value of at most {MAX_VALUE_CHARS} characters"
                )


def _text(value: Any, limit: int) -> bool:
    return isinstance(value, str) and len(value) <= limit
