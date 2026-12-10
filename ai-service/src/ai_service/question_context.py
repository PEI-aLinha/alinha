"""The limits of a question's client data (context.untrusted.history and .organization), as the contract declares them.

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


def check_question_context(context: dict[str, Any]) -> None:
    """Raises InvalidContext when history or organization break the contract. Messages never echo the data."""
    untrusted = context.get("untrusted")
    if not isinstance(untrusted, dict):
        return
    if "history" in untrusted:
        _check_history(untrusted["history"])
    if "organization" in untrusted:
        _check_organization(untrusted["organization"])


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
