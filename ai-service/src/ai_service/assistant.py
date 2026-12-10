"""The assistant side of the `question` task: proposals of platform operations, handoff and the kind of answer.

The model PROPOSES; it never executes anything and never decides alone. It writes, at the very end of its answer,
`<action id="create-asset">{...json...}</action>` tags and, when the person asks for a human, `<handoff reason="requested"/>`.
This module takes the tags out of the text (so they are never shown, never counted as citations and never read as
legal claims) and checks every proposal against the catalogue the core sent in `context.assistant.actions`. The core
validates them again, with the caller's permissions. Parsing is tolerant (a light model gets the format slightly wrong)
and never raises: whatever cannot be understood is dropped.

The handoff reason and the answer kind come from deterministic signals (the question's wording, retrieval scores, output
checks), never from the model's own confidence.
"""

import json
import re
from dataclasses import dataclass, field
from typing import Any

# Contract: DraftRequest.context.assistant.actions maxItems 40; AiDraft.proposedActions maxItems 3.
MAX_PROPOSED_ACTIONS = 3
HANDOFF_REASONS = ("low_confidence", "sensitive_topic", "out_of_scope", "requested")

# `<action id="x">`, `<action id='x'>`, `<action id=x>` and the self-closing `<action id="x"/>`.
_ACTION_OPEN = re.compile(r"<action\s+id\s*=\s*(?:\"([^\"<>]*)\"|'([^'<>]*)'|([^\s\"'<>/]+))\s*(/?)\s*>", re.IGNORECASE)
_ACTION_CLOSE = re.compile(r"</action\s*>", re.IGNORECASE)
_HANDOFF = re.compile(r"<handoff\b[^<>]*?/?>(?:\s*</handoff\s*>)?", re.IGNORECASE)
_HANDOFF_REASON = re.compile(r"reason\s*=\s*(?:\"([^\"]*)\"|'([^']*)'|([^\s\"'/>]+))", re.IGNORECASE)
# A leftover of a tag the model broke (only the closing tag, say).
_STRAY_TAG = re.compile(r"</?(?:action|handoff)\b[^<>]*>?", re.IGNORECASE)
_BLANK_LINES = re.compile(r"\n{3,}")


@dataclass(frozen=True)
class ParsedAnswer:
    """The model's text without the assistant's tags, and what the tags said (not yet validated)."""

    text: str
    proposals: list[tuple[str, dict[str, Any]]] = field(default_factory=list)
    handoff_requested: bool = False


def parse_answer(raw: str) -> ParsedAnswer:
    """Splits ``raw`` into the text to show and the tags the model wrote. Never raises."""
    text = raw if isinstance(raw, str) else ""
    proposals: list[tuple[str, dict[str, Any]]] = []
    kept: list[str] = []
    position = 0
    while True:
        opening = _ACTION_OPEN.search(text, position)
        if opening is None:
            kept.append(text[position:])
            break
        kept.append(text[position:opening.start()])
        action_id = (opening.group(1) or opening.group(2) or opening.group(3) or "").strip()
        body_start = opening.end()
        if opening.group(4):  # self-closing: no params
            proposals.append((action_id, {}))
            position = body_start
            continue
        params, position = _read_params(text, body_start)
        if params is not None:
            proposals.append((action_id, params))
    remainder = "".join(kept)

    requested = False
    for tag in _HANDOFF.finditer(remainder):
        match = _HANDOFF_REASON.search(tag.group(0))
        reason = ((match.group(1) or match.group(2) or match.group(3)) if match else "") or "requested"
        # Only one reason is the model's to give: the person asked. The others come from the service's own signals.
        requested = requested or reason.strip().casefold() == "requested"
    remainder = _HANDOFF.sub("", remainder)
    remainder = _STRAY_TAG.sub("", remainder)
    remainder = _BLANK_LINES.sub("\n\n", remainder).strip()
    return ParsedAnswer(text=remainder, proposals=proposals, handoff_requested=requested)


def _read_params(text: str, start: int) -> tuple[dict[str, Any] | None, int]:
    """The JSON object after an opening tag and where the tag ends (its closing tag when there is one).

    A missing closing tag is tolerated: the object is read from where it starts, whatever follows it. Anything that is
    not a JSON object gives None (the proposal is dropped) and the tag's text is still taken out of the answer, up to
    its closing tag or the next action tag.
    """
    closing = _ACTION_CLOSE.search(text, start)
    following = _ACTION_OPEN.search(text, start)
    limit = min(m.start() for m in (closing, following) if m) if (closing or following) else len(text)
    body = text[start:limit]
    stripped = body.lstrip()
    offset = start + (len(body) - len(stripped))
    params: dict[str, Any] | None = None
    end = limit
    try:
        value, used = json.JSONDecoder().raw_decode(stripped)
    except ValueError:
        value, used = None, 0
    if isinstance(value, dict):
        params = value
        end = offset + used
    if closing and end <= closing.start():
        end = closing.end()  # skip whatever sits between the object and the closing tag
    return params, end


# --- validation against the catalogue the core sent ----------------------------------------------------------------------


def catalogue_of(context: dict[str, Any]) -> dict[str, dict[str, Any]]:
    """context.assistant.actions by id; a malformed entry is left out (the request's limits are checked apart)."""
    assistant = context.get("assistant")
    actions = assistant.get("actions") if isinstance(assistant, dict) else None
    if not isinstance(actions, list):
        return {}
    return {a["id"]: a for a in actions if isinstance(a, dict) and isinstance(a.get("id"), str)}


def can_handoff(context: dict[str, Any]) -> bool:
    """Whether a consultant can take over. Only an explicit `false` turns the suggestions off (the person may always ask)."""
    assistant = context.get("assistant")
    return not (isinstance(assistant, dict) and assistant.get("canHandoff") is False)


def validate_proposals(
    proposals: list[tuple[str, dict[str, Any]]], catalogue: dict[str, dict[str, Any]]
) -> list[dict[str, Any]]:
    """The proposals that fit the catalogue, as ``{"actionId", "params"}``: at most MAX_PROPOSED_ACTIONS, none repeated.

    Dropped: an unknown action id; every param the action does not declare; every `personal` param (the person types it);
    every value that does not fit its declaration (the param, and with it the proposal when the param is required). A
    proposal missing a required param that is not personal is dropped whole.
    """
    valid: list[dict[str, Any]] = []
    for action_id, raw in proposals:
        action = catalogue.get(action_id)
        if action is None:
            continue
        params = _fit_params(action, raw)
        if params is None:
            continue
        proposal = {"actionId": action_id, "params": params}
        if proposal not in valid:
            valid.append(proposal)
        if len(valid) == MAX_PROPOSED_ACTIONS:
            break
    return valid


def _fit_params(action: dict[str, Any], raw: dict[str, Any]) -> dict[str, Any] | None:
    declared = [p for p in action.get("params", []) if isinstance(p, dict) and isinstance(p.get("name"), str)]
    params: dict[str, Any] = {}
    for spec in declared:
        if spec.get("personal") is True:
            continue  # never from the model, even when declared required
        name = spec["name"]
        value = _fit_value(spec, raw[name]) if name in raw else None
        if value is not None:
            params[name] = value
        elif spec.get("required") is True:
            return None
    return params


def _fit_value(spec: dict[str, Any], value: Any) -> Any:
    """``value`` as the declared type, or None when it does not fit (or is blank)."""
    kind = spec.get("type")
    if kind == "integer":
        number = _as_int(value)
        if number is None:
            return None
        low, high = spec.get("minimum"), spec.get("maximum")
        if isinstance(low, int) and number < low or isinstance(high, int) and number > high:
            return None
        return number
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        value = str(value)
    if not isinstance(value, str) or not value.strip():
        return None
    value = value.strip()
    if kind == "enum":
        allowed = [v for v in spec.get("values", []) if isinstance(v, str)]
        return next((v for v in allowed if v == value or v.casefold() == value.casefold()), None)
    if kind == "string":
        limit = spec.get("maxLength")
        return None if isinstance(limit, int) and len(value) > limit else value
    return None


def _as_int(value: Any) -> int | None:
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, float) and value.is_integer():
        return int(value)
    if isinstance(value, str) and re.fullmatch(r"\s*-?\d{1,15}\s*", value):
        return int(value)
    return None


# --- deterministic signals from the question ------------------------------------------------------------------------------

_TRAILING = re.compile(r"[\s.!?,;:]+$")
# A whole message that is only a greeting, thanks, an acknowledgement or a request to rephrase what was said.
_CHITCHAT = re.compile(
    r"^(?:"
    r"(?:olá|ola|oi|hey|hello|hi|bom dia|boa tarde|boa noite)(?:\s+\w+){0,2}"
    r"|(?:muito\s+)?obrigad[oa](?:\s+(?:pela\s+ajuda|por\s+tudo|mesmo))?"
    r"|(?:ok|okay|certo|entendi|percebi|perfeito|boa|combinado|tudo\s+bem|está\s+bem|claro)(?:[\s,]+obrigad[oa])?"
    r"|(?:(?:podes|pode|consegues|consegue)\s+)?explica(?:r)?(?:-me)?(?:\s+isso)?\s+(?:melhor|de\s+novo|outra\s+vez|mais\s+simples|mais\s+devagar)"
    r"|(?:podes|pode)?\s*(?:resumir|resume|resumes)(?:-me)?(?:\s+(?:isso|tudo|em\s+poucas\s+palavras))?"
    r"|(?:(?:podes|pode)\s+)?(?:dar|dá|da)(?:-me)?\s+um\s+exemplo(?:\s+(?:concreto|prático))?"
    r")$",
    re.IGNORECASE,
)


def is_chitchat(question: str) -> bool:
    """Whether the whole question is a greeting, thanks, an acknowledgement or 'explain better / summarise / an example'."""
    text = _TRAILING.sub("", question.strip()).strip()
    return bool(text) and _CHITCHAT.match(text) is not None


_PERSON = r"(?:consultor(?:a|es|as)?|humano|humana|pessoa(?!\s+(?:responsável|designada))|alguém|equipa)"
_HUMAN = re.compile(
    rf"\b(?:falar|conversar|passa\w*|transfer\w*|encaminh\w*)\b[^.?!]{{0,40}}?\b{_PERSON}\b"
    rf"|\b(?:quero|preciso|queria|gostava)\b[^.?!]{{0,20}}?\b{_PERSON}\b",
    re.IGNORECASE,
)


def asks_for_a_person(question: str) -> bool:
    """Whether the question asks to talk to a consultant or a human."""
    return _HUMAN.search(question) is not None


_SENSITIVE = re.compile(
    r"(?<!\w)(?:coimas?|sanç(?:ão|ões)|multas?|responsabilidade|viola[çc](?:ão|ões)\s+de\s+dados|"
    r"fugas?\s+de\s+dados|incidentes?|ransomware|ciberataques?|notificar\s+o\s+cncs|cnpd)(?!\w)",
    re.IGNORECASE,
)


def is_sensitive_topic(question: str) -> bool:
    """Whether the question is about sanctions, incidents, data breaches or liability: a consultant should see it."""
    return _SENSITIVE.search(question) is not None


def handoff_reason(
    *,
    question: str,
    model_asked: bool,
    answer_kind: str | None,
    best_cited_score: float | None,
    low_score: float,
    not_answered: bool,
    suggestions: bool,
) -> str | None:
    """Why a consultant should take over, or None. Priority: requested, low_confidence, out_of_scope, sensitive_topic.

    `requested` is always honoured; the other three are only suggestions and need `suggestions` (the core says a consultant
    can take over). `low_confidence` is a legal answer whose best cited excerpt scored below ``low_score``.
    """
    if model_asked or asks_for_a_person(question):
        return "requested"
    if not suggestions:
        return None
    if answer_kind == "legal" and best_cited_score is not None and best_cited_score < low_score:
        return "low_confidence"
    if not_answered:
        return "out_of_scope"
    if is_sensitive_topic(question):
        return "sensitive_topic"
    return None
