# ADR 0016 — The assistant keeps conversations, and holds drafts for the consultant

- **Status:** accepted
- **Date:** 2026-12-07
- **Supersedes:** ADR 0011 (in part: the "ephemeral" answer)
- **Issues:** #350 (assistant chat, as in the frontend prototype), #193 (FR21)
- **Refs:** technical report RF21, RF23, RF24, RNF12–RNF14, US03, US18; `docs/ai-assistant.md`

## Context
ADR 0011 let the assistant answer the client without a consultant's approval because the answer was ephemeral: nothing
stored, no history, no follow-up memory. It asked to be revisited before the assistant gained history. The report and
the prototype describe a conversational assistant: the "Assistente IA" chat on every page, follow-up questions,
conversations the person can come back to, and policy drafts the assistant prepares by asking about the organization
(RF23/US18), which the consultant edits and approves before the client sees them (RF24/US03, RNF12).

## Decision
- **Conversations are stored in the core**, by the AI Gateway module (`core.aigateway`), per organization (tenant)
  and per person, in schema `core` (`core.assistant_conversation`, `core.assistant_message`). AI is central to the
  platform, not one plugin's feature: the chat is part of the shell on every page, and its API lives next to the gateway.
  The person sees only their own; the organization's consultant sees the ones sent for review. A person can delete a
  conversation, and conversations with no activity for 180 days are deleted (GDPR: storage limitation).
- **History goes to the model as data.** `AiQuestionRequest.history` sends the latest 10 turns (each cut to 1000
  characters) under `context.untrusted.history`, redacted like the question (RNF13). The prompt (`question.v2`) uses it
  only to understand what a follow-up refers to; earlier answers are never a source, and every statement still has to
  cite the excerpts sent with this question.
- **Informative answers stay the exception of ADR 0011**: labelled `aiGenerated`, with their sources, the platform's
  own text when the legislation does not cover the question, and the consultant one click away. Storing them does not
  change that: they explain, they change no platform data.
- **Drafts are not informative answers.** A reply to a request for a draft (a policy, an incident notification, a
  report) is stored held for review: the client sees only that it is waiting for the consultant. The consultant can
  edit it, and the client sees the version the consultant approved (RNF12, RF24).
- **The audit trail never holds message text** (RNF14): it records ids, model, prompt version, sources and date.

## Considered options
- **Keep answers ephemeral and the history only in the browser.** No GDPR scope, but no conversations to come back to,
  no consultant review inside the conversation, and no way to hold a draft: RF23/RF24 would need a second feature.
- **A separate `assistant` plugin.** It would own the conversations, but the chat is on every page (shell) and AI is
  central to the platform; a plugin would also need a shell extension point just to mount a widget.
- **Send every turn and every earlier answer as context without limits.** Better recall, but a long conversation
  crowds out the legislation and grows the redaction surface; 10 turns cover the follow-ups the prototype shows.

## Consequences
- The core owns personal data in free text: it needs the retention job, deletion on request, and tenant isolation
  (`TenantOwnedEntity`, like every plugin table). The events `ConversationSubmittedForReview` and `ConversationReviewed`
  are public types of `core.aigateway`, so the notifications plugin can consume them.
- `Redactor` still cannot find names in free text. The question panel's hint ("Não escreva dados pessoais") stays on
  the chat input.
- A later AI action that changes platform data from the chat (e.g. "apply this to my roadmap") still needs its own
  decision.
