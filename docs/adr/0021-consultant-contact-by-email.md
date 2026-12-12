# ADR 0021 — The client reaches the consultant by e-mail, not through the chat

- **Status:** accepted; amended by ADR 0025 (the consultant is reached in the chat, no e-mail)
- **Date:** 2026-12-10
- **Supersedes:** the parts of ADR 0018 that hand a conversation off from the client's side or by itself
- **Refs:** technical report RF21, US03; ADR 0011, 0018; `docs/ai-assistant.md`

## Context
In production the chat showed up to four "talk to the consultant" controls at once (under the reply, a suggestion card
and the footer), and handed conversations off by itself: a first question about the company's own risks was passed to the
consultant, its reply held, and the assistant stopped answering.

## Decision
- **One control for the client:** "Falar com a equipa de consultoria" at the bottom of the chat, an e-mail to the
  consultant with the person's last question (without an address, the question is copied). No suggestion card, button
  under a reply or suggestion chip.
- **Nothing is handed off by itself.** Every `handoff` signal of the AI Service, `low_confidence` included, only sets
  `handoffSuggested`; no reply is held because of it.
- **Asking for a person** (`HandoffRule`) is answered with a notice that points to the e-mail button. The AI is not
  called and the conversation is not handed off.
- Replies to document requests and policy drafts are still held for the consultant (ADR 0016).

## Consequences
- `POST /api/assistant/conversations/{id}/handoff`, `/reply`, `/handback` and `/handoffs` stay (contract compatibility,
  and conversations already handed off), but the shell no longer starts a handoff. Removing them is a later decision.
- The consultant gets no in-platform notice or context for these requests: the e-mail is the whole context.
