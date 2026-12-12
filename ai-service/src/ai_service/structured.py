"""Structured drafts: one item per action of context.actions (prompts with output="items").

The model's answer is untrusted like any other model output. It becomes AiDraft.items only when it is a JSON object
whose items name every action the request sent, each exactly once, and (for a ranked task) carry the ranks 1..n.
Anything else is refused as a whole (InvalidDraft, 502 invalid_draft): a roadmap with an invented or a missing action
must not reach the consultant as if it were complete. The sources of each item are worked out here from its bracketed
citations (drafts.cited_references), never taken from the model.

Everything here is pure: no I/O, no model call.
"""

import json
from collections.abc import Callable
from typing import Any

from pydantic import BaseModel, ConfigDict, Field
from pydantic.alias_generators import to_camel

# A roadmap has a few dozen actions (Rui's basic level: 28). More is a bug or abuse, and would not fit the output limit.
# The core sends at most 25 actions per request (a longer roadmap is split into parallel batches); this stays a safety limit.
MAX_ACTIONS = 100
MAX_ID_CHARS = 200

# Some models wrap JSON in a Markdown fence even when told not to.
_FENCE = "```"


class InvalidContext(Exception):
    """context.actions is missing or malformed for a task that needs it (HTTP 422 invalid_request)."""


class InvalidDraft(Exception):
    """The model's answer does not match the actions it was given (HTTP 502 invalid_draft).

    The message names the rule broken, never the model's text or an id (they may carry client context).
    """


class DraftItem(BaseModel):
    """Mirrors DraftItem in contracts/ai/ai-service.v1.yaml."""

    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True, extra="forbid")

    action_id: str = Field(min_length=1)
    rank: int | None = Field(default=None, ge=1)
    rationale: str = Field(min_length=1)
    sources: list[str]


def actions_of(context: dict[str, Any]) -> list[dict[str, Any]]:
    """The actions a structured task answers about, checked before the model is called (no tokens spent on a bad request)."""
    actions = context.get("actions")
    if not isinstance(actions, list) or not actions:
        raise InvalidContext("context.actions must be a non-empty list")
    if len(actions) > MAX_ACTIONS:
        raise InvalidContext(f"context.actions has more than {MAX_ACTIONS} actions")
    ids: set[str] = set()
    for action in actions:
        action_id = action.get("id") if isinstance(action, dict) else None
        if not isinstance(action_id, str) or not action_id.strip() or len(action_id) > MAX_ID_CHARS:
            raise InvalidContext("every action needs a non-empty string id")
        if action_id in ids:
            raise InvalidContext("action ids must be unique")
        ids.add(action_id)
    return actions


def _load(answer: str) -> Any:
    text = answer.strip()
    # String operations, not a regex: the answer is the model's and can be long (no backtracking on it).
    if len(text) >= 2 * len(_FENCE) and text.startswith(_FENCE) and text.endswith(_FENCE):
        text = text[len(_FENCE) : -len(_FENCE)]
        if text[:4].lower() == "json":
            text = text[4:]
    try:
        return json.loads(text)
    except ValueError:
        raise InvalidDraft("the answer is not JSON") from None


def parse_items(
    answer: str,
    actions: list[dict[str, Any]],
    *,
    ranked: bool,
    cite: Callable[[str], list[str]],
) -> list[DraftItem]:
    """The model's answer as checked items: ordered by rank when ranked, else in the order of the actions.

    ``cite`` gives the references a text cites, among the excerpts the model was given.
    """
    document = _load(answer)
    raw_items = document.get("items") if isinstance(document, dict) else None
    if not isinstance(raw_items, list):
        raise InvalidDraft('the answer has no "items" list')

    expected = [a["id"] for a in actions]
    seen: dict[str, DraftItem] = {}
    for raw in raw_items:
        if not isinstance(raw, dict):
            raise InvalidDraft("an item is not an object")
        action_id = raw.get("actionId")
        rationale = raw.get("rationale")
        if not isinstance(action_id, str) or action_id not in expected:
            raise InvalidDraft("an item names an action that was not sent")
        if action_id in seen:
            raise InvalidDraft("an action appears more than once")
        if not isinstance(rationale, str) or not rationale.strip():
            raise InvalidDraft("an item has no text")
        rank = raw.get("rank")
        if ranked:
            # bool is an int in Python: true must not pass as rank 1.
            if not isinstance(rank, int) or isinstance(rank, bool) or rank < 1:
                raise InvalidDraft("an item has no positive integer rank")
        else:
            rank = None  # an unranked task ignores any rank the model adds
        rationale = rationale.strip()
        seen[action_id] = DraftItem(action_id=action_id, rank=rank, rationale=rationale, sources=cite(rationale))

    if len(seen) != len(expected):
        raise InvalidDraft("the answer leaves out actions")
    if ranked:
        if sorted(item.rank for item in seen.values()) != list(range(1, len(expected) + 1)):
            raise InvalidDraft("the ranks are not 1..n without ties")
        return sorted(seen.values(), key=lambda item: item.rank)
    return [seen[action_id] for action_id in expected]


def render_text(items: list[DraftItem], actions: list[dict[str, Any]], *, ranked: bool) -> str:
    """The items as plain text, for consumers that read only AiDraft.text: one paragraph per action."""
    titles = {
        a["id"]: a["title"].strip() if isinstance(a.get("title"), str) and a["title"].strip() else a["id"]
        for a in actions
    }
    if ranked:
        return "\n".join(f"{item.rank}. {titles[item.action_id]} — {item.rationale}" for item in items)
    return "\n\n".join(f"{titles[item.action_id]}: {item.rationale}" for item in items)
