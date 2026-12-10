"""The policy task (RF23, contracts/assistant/policies.v1.yaml): checks of its context and its retrieval queries.

context.policy is the platform's catalogue entry (trusted); context.untrusted.policy.answers is what the person wrote
(data). The core sends within these limits; a request outside them is refused before the search and the model
(HTTP 422 invalid_request). Messages never echo the data.
"""

from typing import Any

from ai_service.structured import InvalidContext

POLICY_TASK = "policy"
MAX_ANSWERS = 10
MAX_ANSWER_CHARS = 500
MAX_QUESTIONS = 20
MAX_TITLE_CHARS = 200
MAX_LABEL_CHARS = 300
MAX_ID_CHARS = 64
MAX_LEGISLATION = 10
MAX_QUERY_CHARS = 400


def _text(value: Any, limit: int) -> bool:
    return isinstance(value, str) and bool(value.strip()) and len(value) <= limit


def check_policy_context(context: dict[str, Any]) -> None:
    """Raises InvalidContext when context.policy or its answers break the contract."""
    policy = context.get("policy")
    if not isinstance(policy, dict):
        raise InvalidContext("context.policy must be an object")
    if not _text(policy.get("id"), MAX_ID_CHARS) or not _text(policy.get("title"), MAX_TITLE_CHARS):
        raise InvalidContext("context.policy needs an id and a title")
    legislation = policy.get("legislation", [])
    if not isinstance(legislation, list) or len(legislation) > MAX_LEGISLATION or not all(
        _text(name, MAX_ID_CHARS) for name in legislation
    ):
        raise InvalidContext("context.policy.legislation must be a short list of names")
    questions = policy.get("questions")
    if not isinstance(questions, list) or not questions or len(questions) > MAX_QUESTIONS:
        raise InvalidContext("context.policy.questions must be a non-empty list")
    for question in questions:
        if not isinstance(question, dict) or not _text(question.get("id"), MAX_ID_CHARS) or not _text(
            question.get("label"), MAX_LABEL_CHARS
        ):
            raise InvalidContext("every policy question needs an id and a label")
    untrusted = context.get("untrusted")
    section = untrusted.get("policy", {}) if isinstance(untrusted, dict) else {}
    answers = section.get("answers", []) if isinstance(section, dict) else None
    if not isinstance(answers, list) or len(answers) > MAX_ANSWERS:
        raise InvalidContext(f"context.untrusted.policy.answers must be a list of at most {MAX_ANSWERS} answers")
    for answer in answers:
        if not isinstance(answer, dict) or not _text(answer.get("questionId"), MAX_ID_CHARS):
            raise InvalidContext("every policy answer needs a questionId")
        if not isinstance(answer.get("answer"), str) or len(answer["answer"]) > MAX_ANSWER_CHARS:
            raise InvalidContext(f"every policy answer is a text of at most {MAX_ANSWER_CHARS} characters")


def policy_queries(context: dict[str, Any]) -> list[str]:
    """What to search the legislation for: the policy's title and legislation, never the client's answers."""
    policy = context["policy"]
    legislation = " ".join(policy.get("legislation", []))
    return [f"{policy['title']} {legislation}".strip()[:MAX_QUERY_CHARS]]
