# ADR 0025 — The consultant is reached in the chat: automatic handoff, no e-mail

- **Status:** accepted
- **Date:** 2026-12-12
- **Amends:** ADR 0021 (the client reaches the consultant by e-mail) and the supersession note of ADR 0018
- **Refs:** technical report RF21, US03; ADR 0011, 0018, 0021; `docs/ai-assistant.md`

## Context
ADR 0021 removed the in-chat handoff and pointed the client to an e-mail button. In use that was worse: the person left
the product to write an e-mail, the consultant had no thread to answer in, and the not-answered text ("Pergunte à equipa
de consultoria") sent people to a control that was not obvious. The "Nota:" the model sometimes appended to correct its
own citation also made answers look unreliable.

## Decision
- **Contact is the chat.** The consultant answers in the conversation; no e-mail address, `mailto:` link or copy-the-question
  fallback is offered in the assistant chat. `consultantEmail` is removed from `GET /api/assistant/conversations`.
- **A typed request hands off at once.** When a non-reviewer's message matches `HandoffRule.asksForPerson`, the core stores
  it and hands the conversation off in the same transaction (reason `requested`), without calling the AI.
- **Out of scope and low confidence hand off automatically.** When the AI Service's deterministic `handoff` signal has
  reason `out_of_scope` or `low_confidence`, the core hands off after storing the reply, with that reason and `auto: true`
  in the audit details. `sensitive_topic` only suggests. The decision is the core's, from the service's rule-based signal,
  never from the model's confidence (ADR 0018).
- **One notice.** The person sees a single `notice` saying the conversation was passed to the consulting team, who
  reply in the chat. The footer control «Falar com a equipa de consultoria» is a button that calls
  `POST /api/assistant/conversations/{id}/handoff`.
- **Prompt `question.v9`** drops the e-mail and button from rule 5 and forbids appended correction notes; the AI Service
  also removes a trailing "Nota:" paragraph from answers. Older prompt versions stay as published.

## Consequences
- A conversation can be handed off without the person asking for it (out of scope, low confidence): consultants see more
  handoffs in `GET /api/assistant/handoffs`.
- The FR21 legal assistant (`POST /api/ai/assistant/ask`) loses `consultantEmail` too, the
  `alinha.assistant.consultant-email` property and the `AskConsultant` control of `@alinha/ui`. **Breaking response
  change:** `AssistantAnswer.consultantEmail` is gone (consumers must ignore unknown fields, but a client that read it
  must stop). The not-answered text now says «Pode falar com a equipa de consultoria aqui no chat.». The legal
  assistant remains an ephemeral widget (ADR 0011) with no conversation, so it has no handoff button.

## Amendment: when the core hands off by itself

The automatic handoff needs the answer to fit the AI Service's signal (`AutoHandoffRule`): `out_of_scope` only for a real non-answer, `low_confidence` only for a legal answer, and never for a greeting, thanks or a very short message. It writes its own notice («Não consegui responder a isto com segurança. ...»), distinct from the one for a typed request.
