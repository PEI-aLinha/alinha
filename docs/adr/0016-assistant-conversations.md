# ADR 0016 — The assistant keeps conversations, and holds drafts for the consultant

- **Status:** accepted; amended by ADR 0022 (the chat is also a page)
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
  characters, after redaction) under `context.untrusted.history`, redacted like the question (RNF13). The prompt (`question.v2` onwards) uses it
  only to understand what a follow-up refers to; earlier answers are never a source, and every statement still has to
  cite the excerpts sent with this question.
- **Informative answers stay the exception of ADR 0011**: labelled `aiGenerated`, with their sources, the platform's
  own text when the legislation does not cover the question, and the consultant one click away. Storing them does not
  change that: they explain, they change no platform data.
- **Drafts are not informative answers.** A reply to a request for a draft (a policy, an incident notification, a
  report) is stored held for review: the client sees only that it is waiting for the consultant. The consultant can
  edit it, and the client sees the version the consultant approved (RNF12, RF24).
- **Which replies are held is decided in layers**, so a request the rule misses does not reach the client as a draft:
  - every reply in a `policy_draft` conversation is held. The kind is in the contract for RF23's guided flow (#355),
    which ADR 0020 added (it was refused with 422 `POLICY_DRAFT_NOT_AVAILABLE` until then);
  - `ReviewRule` holds a reply when the question asks for a document to be written: a write intent (an imperative or a
    request: «escreve», «prepara», «preciso de», «draft», «write»…) followed by a document noun (política, carta,
    minuta, modelo, comunicação, notificação, relatório, plano, policy, letter, notice, report…), or a noun that is a
    draft by itself (rascunho, minuta, template, draft). A question about a document is not a request for one
    («Quando tenho de fazer a notificação de um incidente?» is answered at once). The next question after a draft
    request is held too, so a follow-up («faz isso», «agora em formato formal») cannot get the draft out; while the
    conversation waits for review, so is any question after a held draft request, even with an ordinary one between.
    The rule is checked again when the reply is stored, under the conversation's lock;
  - a keyword rule on the question fails open on wording it does not list (another language, a typo, a paraphrase).
    So the reply is checked too (`ReviewRule.looksLikeDocument`): a reply shaped like a document — a Markdown
    heading, a letter's salutation or closing («Exmos. Senhores», «Assunto:», «Com os melhores cumprimentos»), a blank
    to fill in («[Nome da empresa]») — is held whatever was asked. The question prompt asks for plain answers, so
    this should over-hold rarely; when it does, the consultant approves the reply as it is;
  - the question prompt (`question.v4`) refuses to write documents in a question conversation and points to the
    policy-draft flow, for the requests the rule does not recognise.
  Deterministic rules on the question and on the reply's shape, never the model's judgement, decide what is held.
  The accepted residual risk: a document-like text in plain paragraphs, asked in wording the question rule does not
  know, which the prompt failed to refuse. A classifier is not worth it for the MVP; the audit trail
  (`assistant.message-answered`) shows what was answered unheld.
- **A consultant's own conversations are never held.** A person with `conversation:review` who asks for a draft is
  already the consultant: the review protects the client (RNF12), and a second consultant is not needed for their own
  working drafts. Their conversations are never sent for review, and the notice of a conversation sent for review never
  goes to its owner.
- **A person never approves their own conversation.** A reviewer who owns a conversation gets 403
  `CONVERSATION_SELF_REVIEW`, and never sees its held text: holding back a reply depends on who owns it, not only on
  the `conversation:review` permission.
- **What the consultant sees.** Until its first review, the consultant sees all of the conversation. A review marks
  every message the consultant saw as shared (`assistant_message.shared`), and from then on the consultant sees only
  shared messages: what the person asks afterwards is theirs again. If a later reply is held, its question and reply
  are stored shared, so the conversation waits for review again and the consultant sees what they saw before plus the
  newly held exchanges, never the ordinary questions in between. The owner always sees everything.
- **A question is stored with its answer.** The AI is called first, and the question and the reply are stored in one
  transaction; when the AI is unavailable nothing is stored (503) and the page keeps the question to send again. The
  conversation row is locked while a reply or a review is stored, so the two never interleave and a conversation is
  reviewed once per hold.
- **The audit trail never holds message text** (RNF14): it records ids, model, prompt version, sources and date.
  The provenance goes with `assistant.message-answered`; an answer the output checks refused is recorded as
  `ai.assistant-rejected` with its reason, as on the page assistant.
- **A consultant's edit replaces the reply.** An edited "not answered" reply is the consultant's answer: it is no longer
  marked not answered, so the client is not offered to ask the consultant who just answered.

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
