# ADR 0018 — A consultant can take over the assistant's conversation

- **Status:** accepted; the client side and the automatic handoff are superseded by ADR 0021, and in turn amended by ADR 0025
- **Date:** 2026-12-10
- **Supersedes:** none (extends ADR 0016)
- **Refs:** technical report RF21, RNF05, RNF12–RNF15, US03; ADR 0011, 0016, 0017; `docs/ai-assistant.md`,
  `docs/ai-assistant.md`

## Context
RF21 offers "ask the consultant" when the legislation does not cover a question, as a button that opens an e-mail. The
person leaves the chat, the consultant has no context, and the assistant keeps answering questions it is bad at. Chat
products with a human fallback (Tally-style) let the person pass the conversation to a person in one click, and the
person who answers sees everything said so far. A model's own "confidence" is a poor reason to hand off, so the decision
must rest on signals the platform can check.

## Decision
- **A conversation can be `handed_off`.** The owner asks (`POST /api/assistant/conversations/{id}/handoff`, or a message
  that a deterministic Portuguese rule, `HandoffRule`, recognises as asking for a person), or the core decides from the
  AI Service's `handoff` signal. While handed off the assistant does not answer: the person's messages are stored for
  the consultant and the AI is not called.
- **Deterministic signals, decided by the core.** The AI Service sends `handoff {suggested, reason}` computed from the
  retrieval score, the output checks, a sensitive-topic list and the wording, never from the model's confidence. The
  core applies the policy: `low_confidence` hands off and holds that reply for the consultant (the person is not shown
  a reply the platform does not trust); `out_of_scope` hands off the second time in a row (the first only suggests);
  `requested` hands off; `sensitive_topic` only suggests (the page shows a one-click card). Suggested is never forced:
  the person stays in control, and may always ask.
- **The consultant joins the same thread.** `POST .../reply` (`conversation:review`, only while handed off, never in a
  consultant's own conversation) writes a `consultant` message, visible to the person at once; `POST .../handback`
  gives the conversation back (`reviewed`, the assistant answers again). Handing off marks every existing message
  `shared`, so the consultant sees the whole thread, and a `notice` message tells the person in Portuguese: the person
  is never surprised that a consultant can read what they wrote (RNF15). This extends ADR 0016's rule on what reviewers
  see: the handoff is something the person asked for, or was told about.
- **A held reply stays reviewable.** Approving a held reply of a handed-off conversation keeps it handed off. A hand
  back with a reply still held leaves the conversation `awaiting_review`, so the reply can be approved or edited.
- **Events and audit.** `ConversationHandedOff` (with the reason), `ConversationHandedBack` and
  `ConversationConsultantReplied` are published after the state change; every write is audited in its transaction with
  ids and flags, never the text (RNF04, RNF14).
- **Self-review stays impossible.** A consultant who owns the conversation cannot reply or hand back
  (`CONVERSATION_SELF_REVIEW`): another consultant must.

## Considered options
- **Keep the mailto button.** No state, no context for the consultant, and nothing stops the assistant from answering what
  it cannot. Rejected: it is the problem.
- **Hand off on the model's self-reported confidence.** Easy, but unreliable and unauditable. Rejected for the
  deterministic signals above.
- **Let the AI answer next to the consultant.** Two voices in one thread confuse the person and risk contradicting the
  consultant. Rejected: the assistant pauses until the hand back.
- **A separate "inbox" resource for handed-off conversations.** More API for the same data; the consultant already lists
  the conversations they may review, and `/portfolio` can filter by status.

## Consequences
- Conversations have a new status and handoff columns (migration `V20261208100000__core_assistant_handoff.sql`), and
  messages a stored `notice` role. A hand off is only as good as the consultant seeing it: the notifications plugin
  should consume `ConversationHandedOff` (not done yet).
- The frontend must show the handoff state, the notice and the consultant's messages, offer the one-click card on
  `handoffSuggested`, and stop expecting an assistant reply while `handoff.active`.
- Consultant messages and notices are not sent to the AI after the hand back (the history stays the question-and-answer
  pairs the person saw); revisit if the assistant needs what the consultant decided.
