# ADR 0019 — The assistant proposes operations, the person confirms them

- **Status:** accepted
- **Date:** 2026-12-10
- **Supersedes:** none (extends ADR 0016 and 0017; amends RF21's "apenas na legislação")
- **Refs:** technical report RF21, RNF03–RNF08, RNF12, RNF13, US03, US35; `docs/ai-assistant.md`,
  `docs/ai-assistant.md`

## Context
The chat explains and answers, but a person who asks "como registo o servidor?" still has to find the page and fill in
the form. An assistant that operates the platform for them is the natural next step, and also the riskiest: a model
that writes platform data is exposed to prompt injection (documents and evidence are untrusted), to wrong arguments,
and to doing what the person may not do. The report asks for none of it: RF21 is a legal Q&A restricted to the
reference legislation. This is an extension, and this ADR says so.

## Decision
- **The model proposes, the person confirms, the platform acts as the person.** The AI Service returns at most three
  `proposedActions` (`actionId`, `params`). The core turns each valid one into a `ProposedAction` card. After the click,
  the **shell** calls the plugin's own endpoint with the person's session, so `@RequiresPermission`, the tenant filter
  and the plugin's audit apply exactly as for a click in the UI. The core never calls a plugin, and the AI Service never
  writes platform data (RNF11). The shell reports the outcome (`POST .../actions/{actionId}/result`: `executed`,
  `dismissed`, `failed`); the core stores it, audits `assistant.action-<outcome>` (action id and conversation id) and
  refuses a second report.
- **A catalogue as data, and a hook for plugins.** `contracts/assistant/actions.v1.yaml` (since the chat improvements, `actions.v2.yaml`; `actions.v3.yaml` adds the vendor asset type: the same plus the pages `assessment/review` and `roadmap` and the action `request-ai-roadmap`, which the assessment plugin implements; the core loads v2 and v1 stays unchanged) lists the operations (id, kind
  `navigate` or `write`, label, description, permission, request with optional `{param}` placeholders, typed params).
  It is read at runtime from the core jar and is immutable once published (a change is the next version file). A plugin
  contributes its own operations with an `AssistantActionProvider` bean (`core.aigateway`, the same spec shape), which
  needs no core change (RNF17). **No MVP plugin needs to**: the catalogue covers opening pages, assets, critical
  services, risks (consultant), starting an assessment, inviting an analyst and marking notifications read. No plugin is
  affected by this ADR.
- **The core never trusts the AI Service.** What is offered is filtered by the caller's permissions (open-page per page);
  what comes back is validated again: known and offered id, permitted caller, params against the spec (type, enum,
  range, length, nothing coerced), unknown params dropped, at most 3, invalid proposals dropped (only the count is
  logged). The card's title and summary come from the core (the label and a Portuguese sentence built from the params),
  never from AI text.
- **Personal values never pass through the model** (RNF13). A `personal` param (an e-mail, a NIF) is neither sent in the
  catalogue as something to fill in nor accepted back: it is listed in `personalParams` and the person types it in the
  card.
- **Never offered, whatever the permission:** validating results or the roadmap (RNF12), connecting an external system
  (RNF09), authorising a domain (ADR 0009), setting a status or level (RNF05). A confirmation card is not an approval.
  *Amended by ADR 0031:* the assistant may propose a person's answer to a question (the person confirms, only then is it saved);
  the status or level still comes only from the Compliance Engine.
- **Answer kinds amend RF21.** Besides cited legal answers and the organization's own data (ADR 0017), the chat may give
  labelled general guidance and conversational turns that cite nothing, provided they make no legal claim. `answerKind`
  (`legal`, `organization`, `guidance`, `conversation`) is derived from what the answer cites, by the AI Service and again
  by `AiOutputChecks`; invented citations stay refused.

## Considered options
- **The core executes the operation.** Needs the core to call plugins (forbidden, ADR 0012) or every plugin to expose an
  internal API; and the audit would say the assistant, not the person, wrote. Rejected.
- **The AI Service calls the platform's API with the person's token.** The AI Service would hold credentials and write
  data (RNF11). Rejected.
- **Free-form tool calls without a catalogue.** Nothing to validate against. Rejected.
- **Silent execution of low-risk operations.** Saves a click but breaks "no write without a person's click". Rejected.

## Consequences
- The confirmation card, the call with the person's session and the result report are the frontend's (the shell).
- A plugin that adds an operation also owns its endpoint's permission and tests; the catalogue entry must name the same
  permission, and a mismatch shows as the plugin's own 403 after the click.
- Context ids (an assessment id) cannot be in the shared catalogue: the plugin contributes them as an
  `AssistantActionProvider`.
- The proposals reach the owner only; a consultant reading the thread sees the message without cards.

## Amendment: the card is a form

People rarely give every value in one sentence, and a proposal dropped for a missing one came out as "not covered by the
legislation". The card now has an input for each param of a `write` that is neither personal nor part of the path: the
person fills in or corrects values before confirming. The plugin's endpoint still validates them with the person's own
session. A newer proposal of the same operation about the same thing replaces the pending card (`superseded`),
and two such proposals in one reply become one card.
