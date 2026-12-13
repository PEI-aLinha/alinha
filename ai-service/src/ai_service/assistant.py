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
import unicodedata
from dataclasses import dataclass, field
from typing import Any

# Contract: DraftRequest.context.assistant.actions maxItems 40; AiDraft.proposedActions maxItems 3.
MAX_PROPOSED_ACTIONS = 3
HANDOFF_REASONS = ("low_confidence", "sensitive_topic", "out_of_scope", "requested")

# `<action id="x">`, `<action id='x'>`, `<action id=x>` and the self-closing `<action id="x"/>`.
_ACTION_OPEN = re.compile(r"<action\s+id\s*=\s*(?:\"([^\"<>]*)\"|'([^'<>]*)'|([^\s\"'<>/{]+))\s*(?:(/?)\s*>|(?=\{))", re.IGNORECASE)
_ACTION_CLOSE = re.compile(r"</action\s*>", re.IGNORECASE)
_HANDOFF = re.compile(r"<handoff\b[^<>]*?/?>(?:\s*</handoff\s*>)?", re.IGNORECASE)
_HANDOFF_REASON = re.compile(r"reason\s*=\s*(?:\"([^\"]*)\"|'([^']*)'|([^\s\"'/>]+))", re.IGNORECASE)
# A leftover of a tag the model broke (only the closing tag, say).
_STRAY_TAG = re.compile(r"</?(?:action|handoff)\b[^<>]*>?", re.IGNORECASE)
_BLANK_LINES = re.compile(r"\n{3,}")
_SPACES = re.compile(r"\s+")
# What the platform's own sentence says ("Vou passar a conversa à equipa de consultoria; vão responder-lhe aqui no chat").
# An offer ("posso passar a conversa") does not match: only the announcement does. Text without accents.
_ANNOUNCES_HANDOFF = re.compile(r"\bvou passar (?:a|esta) conversa\b|\bvao responder-lhe aqui no chat\b")
_TAG_END = re.compile(r"\s*/?>")
_UUID = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", re.IGNORECASE)
_UUID_LENGTH = 36


@dataclass(frozen=True)
class ParsedAnswer:
    """The model's text without the assistant's tags, and what the tags said (not yet validated)."""

    text: str
    proposals: list[tuple[str, dict[str, Any]]] = field(default_factory=list)
    handoff_requested: bool = False
    # The text tells the person the conversation goes to the team, with no tag: a reason of the service's own wins over it.
    handoff_announced: bool = False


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
    # The model said it hands the conversation over, tag or not: the person was told, so it must happen.
    announced = _ANNOUNCES_HANDOFF.search(_plain(remainder)) is not None
    remainder = _HANDOFF.sub("", remainder)
    remainder = _STRAY_TAG.sub("", remainder)
    remainder = _BLANK_LINES.sub("\n\n", remainder).strip()
    return ParsedAnswer(text=remainder, proposals=proposals, handoff_requested=requested, handoff_announced=announced)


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
    elif params is not None and (tail := _TAG_END.match(text, end)):
        end = tail.end()  # the "/>" of a tag that never got its ">" before the object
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
    every value that does not fit its declaration. A proposal missing a required param that is neither personal nor
    `fillable` (the person types it in the card) is dropped whole.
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
        elif spec.get("required") is True and spec.get("fillable") is not True:
            return None  # the person cannot type it in the card (an id, a page)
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
        # An id copied with its fact's label ("id=<uuid>; NIS2 ..."): keep the id when there is exactly one.
        if limit == _UUID_LENGTH and len(value) > limit:
            ids = _UUID.findall(value)
            value = ids[0] if len(ids) == 1 else value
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
# A whole message that asks to rephrase or shorten what was said: it talks about the answer, not about the law.
_REPHRASE = re.compile(
    r"^(?:"
    r"(?:(?:podes|pode|consegues|consegue)\s+)?explica(?:r)?(?:-me)?(?:\s+isso)?\s+(?:melhor|de\s+novo|outra\s+vez|mais\s+simples|mais\s+devagar)"
    r"|(?:podes|pode)?\s*(?:resumir|resume|resumes)(?:-me)?(?:\s+(?:isso|tudo|em\s+poucas\s+palavras))?"
    r"|(?:(?:podes|pode)\s+)?(?:dar|dá|da)(?:-me)?\s+um\s+exemplo(?:\s+(?:concreto|prático))?"
    r")$",
    re.IGNORECASE,
)
# A greeting that opens the message ("olá", "bom dia"), followed by at most two words: a name ("olá Maria") or courtesy.
_GREETING = re.compile(r"^(?:olá|ola|oi|hey|hello|hi|bom dia|boa tarde|boa noite)(?P<rest>(?:[\s,]+\w+){0,2})$", re.IGNORECASE)
# Phrases of thanks that name what is thanked: taken out before the words are checked ("pela ajuda" holds a word, "ajuda",
# that would be a request on its own: "preciso de ajuda").
_THANKED = re.compile(r"\b(?:pela|pelo|por)\s+(?:ajuda|tudo|esclarecimento|resposta|explicacao|atencao|paciencia|disponibilidade)(?:\s+toda)?\b|\bde\s+nada\b")
# The words of a courtesy message: thanks, greetings, acknowledgements, praise and goodbyes (no accents, lower case).
# COURTESY_CORE names the message as one (at least one of them is needed); the rest may only accompany them. Everything
# else (a topic, a verb of asking, "mas", "não") makes it a message with content: a real question that merely starts
# with "obrigado, mas..." is not courtesy.
_COURTESY_CORE = frozenset(
    "obrigado obrigada obrigadinho obrigadinha obrigadissimo obrigadissima agradeco agradecido agradecida grato grata gratos "
    "gratas valeu thanks thank merci ola oi hey hello hi ok okay certo entendi percebi perfeito perfeita combinado "
    "excelente otimo otima fantastico fantastica maravilha fixe pronto entendido compreendido exato exatamente claro "
    "tchau adeus cumprimentos ajudou ajudaste util uteis esclarecedor esclarecedora".split()
)
_COURTESY_FILLER = frozenset(
    "muito muita muitas muitos mesmo isso isto era foi e eh ja agora assim tudo bem esta sim boa bom dia tarde noite ate logo "
    "amanha semana proxima fim trabalho que queria precisava nao equipa o a as os um uma de da do em me te nos vos tambem so mais "
    "super imenso imensamente ficou".split()
)
_MAX_COURTESY_WORDS = 10
_WORD = re.compile(r"\w+")


def _plain(text: str) -> str:
    return "".join(c for c in unicodedata.normalize("NFD", text.casefold()) if unicodedata.category(c) != "Mn")


def is_courtesy(question: str) -> bool:
    """Whether the whole message is a greeting, thanks or an acknowledgement, with no question and nothing else in it.

    "obrigado, ajudou muito!", "Obrigada!! Era isto mesmo", "ok, perfeito, obrigado", "bom dia". A "?" before the end, or any
    word that is not courtesy ("obrigado, mas o prazo?", "obrigado, e a NIS2?", "ok, regista o ativo"), makes it a real
    message. Such a message needs no legislation: the search is skipped (drafts.py) and the answer is a `conversation`.
    """
    text = _TRAILING.sub("", question.strip()).strip()
    if not text or "?" in text:
        return False
    greeting = _GREETING.match(text)
    if greeting and all(w[0].isupper() or _plain(w) in _COURTESY_CORE | _COURTESY_FILLER for w in _WORD.findall(greeting["rest"])):
        return True
    words = _WORD.findall(_THANKED.sub(" ", _plain(text)))
    if not words or len(words) > _MAX_COURTESY_WORDS:
        return False
    return all(w in _COURTESY_CORE or w in _COURTESY_FILLER for w in words) and any(w in _COURTESY_CORE for w in words)


def is_chitchat(question: str) -> bool:
    """Whether the whole question is courtesy (see is_courtesy) or 'explain better / summarise / an example'."""
    if is_courtesy(question):
        return True
    text = _TRAILING.sub("", question.strip()).strip()
    return bool(text) and _REPHRASE.match(text) is not None


# What a request for a person says. The core has the same rule (HandoffRule.kt, on the text without accents): keep the two
# in step. Advice about seeing one ("devo falar com um consultor?") is a question, not a request.
_WHO = (
    r"(?:(?:meu|minha|nosso|nossa)\s+)?(?:consultor(?:a|es|as)?|humano|humana|pessoa(?!\s+(?:responsavel|designada))|alguem|"
    r"tecnico|tecnica|equipa(?:\s+de\s+consultoria)?)"
)
_THE = r"(?:(?:um|uma|o|a)\s+)?"
_ASKS_ADVICE = re.compile(r"^(?:sera\s+que\s+)?(?:devo|deverei|devemos|e\s+necessario|tenho\s+de|temos\s+de|e\s+obrigatorio)\s")
_HUMAN = re.compile(
    rf"\b(?:falar|conversar|contactar|contatar|ligar)\s+(?:com|a|para)\s+{_THE}{_WHO}\b"
    rf"|\b(?:quero|queria|gostava\s+de\s+ter|preciso\s+de|precisava\s+de|necessito\s+de)\s+{_THE}{_WHO}\b"
    r"|\b(?:quero|queria|preciso\s+de|precisava\s+de)\s+(?:de\s+)?atendimento\s+humano\b"
    rf"|\b(?:passa|passar|passe|passem)(?:-me)?(?:\s+(?:isto|isso|a\s+conversa|esta\s+conversa|a\s+minha\s+conversa))?"
    rf"\s+(?:ao|a|para\s+o|para\s+a|para\s+um|para\s+uma|a\s+um|a\s+uma)\s+{_THE}{_WHO}\b"
    rf"|\b(?:transfere|transferir|transfira|transfiram)(?:-me)?(?:\s+(?:isto|isso|a\s+conversa|esta\s+conversa))?"
    rf"\s+(?:ao|a|para\s+o|para\s+a|para\s+um|para\s+uma|a\s+um|a\s+uma)\s+{_THE}{_WHO}\b"
    rf"|\bchama(?:r|m)?\s+{_THE}{_WHO}\b"
    rf"|\bencaminh(?:a|ar|e|em)\b.{{0,30}}\b(?:para|ao|a)\s+{_THE}{_WHO}\b"
)


# The words the rule above hangs on. A token one or two edits away ("consult", "cosultr", "falat") is read as the word:
# people type fast, and a request for a person must never be missed over a typo. The core has the same list (HandoffRule.kt).
_VOCABULARY = (
    "consultor", "consultora", "consultores", "consultoras", "humano", "humana", "tecnico", "tecnica",
    "falar", "conversar", "contactar", "contatar", "quero", "queria", "preciso", "precisava", "passar", "transferir",
)
# Real words one edit from a vocabulary word: never corrected.
_KNOWN_WORDS = frozenset({"consultoria", "consultorias", "consultorio", "consultorios", "tecnicas", "humanos", "humanas", "pessoal"})
_MIN_FUZZY_LENGTH = 4
_LONG_WORD = 7


def _edit_distance(a: str, b: str, limit: int) -> int:
    """Levenshtein distance, giving up (returning limit + 1) once it must exceed ``limit``."""
    if abs(len(a) - len(b)) > limit:
        return limit + 1
    previous = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        current = [i]
        for j, cb in enumerate(b, 1):
            current.append(min(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + (ca != cb)))
        if min(current) > limit:
            return limit + 1
        previous = current
    return previous[-1]


def canonical_words(plain: str) -> str:
    """``plain`` (no accents, lower case) with each near-miss of a vocabulary word replaced by the word."""
    out = []
    for token in plain.split(" "):
        word = token
        if len(token) >= _MIN_FUZZY_LENGTH and token not in _VOCABULARY and token not in _KNOWN_WORDS:
            limit = 2 if len(token) >= _LONG_WORD else 1
            best = min(((_edit_distance(token, w, limit), w) for w in _VOCABULARY), default=(limit + 1, token))
            if best[0] <= limit and token[0] == best[1][0]:
                word = best[1]
        out.append(word)
    return " ".join(out)


def asks_for_a_person(question: str) -> bool:
    """Whether the question asks to talk to a consultant or a human."""
    plain = canonical_words(_SPACES.sub(" ", _plain(question)).strip())
    return _ASKS_ADVICE.search(plain) is None and _HUMAN.search(plain) is not None


# Sanctions, incidents, breaches and liability: what a consultant should see. The text is searched without accents or case,
# so "sanção", "sancao" and "SANÇÃO" are the same; each alternative is a stem, so "multados" and "multa" both match.
_SENSITIVE = re.compile(
    r"(?<!\w)(?:"
    r"coima\w*|sanc(?:ao|oes)|sancionad\w*|multa\w*|contraordena\w+|"  # penalties
    r"responsabilidade|responsabilizad\w*|"  # liability
    r"viola(?:cao|coes)\s+(?:de|dos|do)\s+(?:dados|seguranca)|"  # breaches
    r"(?:fuga|fugas|vazamento|vazamentos|roubo|perda)\s+(?:de|dos|do)\s+(?:dados|informacao|informacoes)|"
    r"(?:dados|informacao|informacoes)\s+(?:\w+\s+){0,2}(?:vazad|roubad|exposto|perdid|comprometid|sequestrad|encriptad|cifrad)\w*|"
    r"incidentes?|ransomware|ciberataques?|ciber-ataques?|"  # incidents
    r"(?:fomos|foi|fui|estamos?\s+a\s+ser|somos|vamos\s+ser|podemos\s+ser|ser)\s+(?:\w+\s+)?(?:atacad|hackead|infetad|invadid|vitimas?\s+d)\w*|"
    r"hackead\w+|hackers?|"
    r"notificar\s+o\s+cncs|cnpd"
    r")(?!\w)",
)


def is_sensitive_topic(question: str) -> bool:
    """Whether the question is about sanctions, incidents, data breaches or liability: a consultant should see it.

    Only ever a suggestion (ADR 0018): the person stays in control, so an educational mention ("o que é uma multa?") is
    offered the card too, and never handed off.
    """
    return _SENSITIVE.search(_plain(question)) is not None


def handoff_reason(
    *,
    question: str,
    model_asked: bool,
    answer_kind: str | None,
    best_cited_score: float | None,
    low_score: float,
    not_answered: bool,
    suggestions: bool,
    announced: bool = False,
) -> str | None:
    """Why a consultant should take over, or None. Priority: requested, low_confidence, out_of_scope, sensitive_topic.

    `requested` is always honoured; the other three are only suggestions and need `suggestions` (the core says a consultant
    can take over). `low_confidence` is a legal answer whose best cited excerpt scored below ``low_score``.
    """
    if model_asked or asks_for_a_person(question):
        return "requested"
    if suggestions:
        if answer_kind == "legal" and best_cited_score is not None and best_cited_score < low_score:
            return "low_confidence"
        if not_answered:
            return "out_of_scope"
        if is_sensitive_topic(question):
            return "sensitive_topic"
    # No reason of its own, but the answer told the person the team takes over: then it does (a promise is kept).
    return "requested" if announced else None
