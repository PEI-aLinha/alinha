# ADR 0031 — The assistant may propose answers and help with triage; a person confirms and decides

- **Status:** accepted; amends ADR 0019 (what is never offered), ADR 0023 (the «not built» suggested answer) and ADR 0030 (tool and
  action slots)
- **Refs:** technical report RNF05, RNF12, RNF14; ADR 0009, 0019, 0023, 0030

## Context

The assistant could read the company's data and propose a handful of operations (ADR 0019, 0023), but not the one that matters most
to a small company: answering the assessment. The questionnaire is long and written in the language of the regulation, and the
person who knows the answer is a manager, not a security specialist. Talking through each question in the chat, with the assistant
explaining it and writing down what the person says, is how they would do it with a consultant beside them.

ADR 0023 left this open as a decision for the product owner («Not built: an AI-suggested answer»), because RNF05 was read as «the AI
never answers». The product owner has decided: the assistant may **propose** the person's answer; the answer is still theirs.

## Decision

- **RNF05, restated.** The Compliance Engine stays the **sole source of control status** (compliant, gap, level): deterministic,
  versioned rules over the catalogues and the evidence, never an LLM. What changes is who may *write down an answer*: the AI may
  propose it, and **only a person's confirmation saves it**. A proposed answer is an input to the rules, exactly like one typed
  into the form; the assistant never states, and the eval fails it if it states, that a control is compliant or not.
- **Questionnaire in the chat.** `save-answer` (for the analyst's own question) and `save-assigned-answer` (for a question assigned
  to the person) are ordinary catalogue operations of the assessment plugin: the model proposes them with a reason, the person edits
  and confirms the card, and the shell calls the plugin's endpoint with the person's own session. The prompt (`question.v15`) tells
  the model to go question by question, to take the answer from the person's words only («unknown» is a valid answer, «yes» is never
  picked for them), and never to say an answer is saved before the card is confirmed.
- **Audit.** Every confirmed card is audited as before (`assistant.action-executed` with the action id and the conversation id), and
  the plugin audits the write as the person's own, in the same transaction as the write (RNF04). Nothing the assistant proposes and the
  person dismisses leaves a trace but the dismissal.
- **Triage is read-only support.** New read tools let the consultant ask for the findings of an assessment or a roadmap waiting for
  validation (gaps, answers without a reason, what changed). The assistant summarises and may **suggest** validating or returning,
  with a draft message. It never validates or returns: that is the consultant's own click (RNF12) and no operation exists for it.
- **What stays human, whatever the permission:** validating results or the roadmap and returning them (RNF12), connecting systems and
  authorising domains (ADR 0009, RNF09), and registration. A confirmation card is not an approval.
- **Destructive operations** (remove a member, revoke an invitation, delete an asset or a service, archive a risk, cancel a task,
  undelegate a question) are proposable but the prompt asks for the person's own words first and a plain description of what is lost;
  the card is the second confirmation.
- **At most 3 cards per answer** (the AI contract's `proposedActions` limit): the assistant picks the most useful and offers the rest.
- **64 tools and context actions per request** (was 40): the plugins added around 25 operations and more read tools. A compatible
  widening of `contracts/ai/ai-service.v1.yaml` (`maxItems`), and `AssistantToolRegistry.MAX_TOOLS`, `MAX_CONTEXT_ACTIONS`, the AI
  Service's `MAX_TOOLS` and `MAX_ASSISTANT_ACTIONS` move together. A tool name is `propose_` plus the action id and stays within 64
  characters, so an action id has at most 56.
- **Catalogue v4** (`contracts/assistant/actions.v4.yaml`; v1 to v3 stay as published): `open-page` gains `audit-readiness` and
  `integrations`, both behind `dashboard:read`. A calendar page is not added: no page is reserved for consultants, so a client could be
  sent to a pane that does not exist. `mark-notification-read` (one of the person's own notifications) is left out of the portfolio
  assistant, like `mark-notifications-read`.
- **Flat bodies, and why PATCH endpoints were added.** The shell builds the request body from the card's params, flat, and the core
  checks it against the spec. An operation that needs a nested body, or that changes some fields of a record, cannot be expressed
  against a `PUT` of the whole record, so the plugins added `PATCH` endpoints that take only the fields given (ADR 0023,
  amendment). Nothing about the plugin's authorisation changes: they carry the same `@RequiresPermission` and audit as the page.

## Consequences

- A person can complete the questionnaire by talking, and a consultant gets a first read of what is waiting for validation, with the
  decision still theirs.
- The invariant «AI drafts, humans decide» holds: nothing the AI proposes is saved without a click, and no status comes from the AI.
- `question.v15` (the rules in `ai-service/src/ai_service/prompts.py`, `ACTION_RULES`) becomes the chat's default once registered on top of v13/v14; earlier versions stay as published. The eval (`ai-service/eval`) gains scenarios for the
  questionnaire flow, the refusal to say «saved» before confirmation, triage that never validates, and wording that reinforces
  destructive operations; the `decides_compliance` check ignores a sentence that proposes an answer for confirmation and still flags
  the model stating a control's status.
- A model with 64 tools may choose worse; the proposal tools are kept first and the read tools fill the rest (ADR 0030).
