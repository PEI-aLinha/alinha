# ADR 0030 — The portfolio assistant can propose, and the consultant confirm, actions

- **Status:** accepted; amends ADR 0028 (read-only, no cards) and applies ADR 0019 and ADR 0023 to a consultant's portfolio

## Context

ADR 0028 made the portfolio assistant read-only: «para registar algo, abra a empresa». A consultant who sees in the portfolio that
a client has no VPN registered must leave the chat, open the company and repeat the request there. The per-client assistant
already knows how to turn a sentence into a validated card that a person confirms (ADR 0019, ADR 0023); the portfolio only
lacked a way to say **which client** the card is about.

## Decision

- **Same machinery, one more parameter.** The portfolio assistant has the `propose_<operation>` tools of the per-client
  assistant (the catalogue `contracts/assistant/actions.v2.yaml` and the plugins' `AssistantActionProvider` beans, so a new
  operation reaches it with no further work), each with a required `organization_id` first. Validation of the other
  params, the card's form, labels and pre-fill rules are `AssistantActions`' own, unchanged. «The AI proposes, the human
  confirms»: nothing is ever auto-executed. `mark-notifications-read` (the person's own data) is not offered.
- **The client is checked by the core.** `organization_id` must be in `TenantContext.assignedTenants()` (the token's claim,
  never the body). Missing, malformed or not in the claim is the same `invalid`, with no card and nothing that says whether
  such an organization exists. Then the card is built **as that client** (`AssignedTenantReads.readOne`, read-only),
  so the consultant's permission for the operation is checked there (`denied` otherwise) and a param that names a
  record (an asset to change) must be one a tool returned **for that client** in this turn: records are tracked per client,
  never shared. The card carries `organizationId` and `organizationName` (`ProposedAction`, `ProposedActionView`), so the page
  can head it «Águeda: Registar um ativo». One card is one client; the same operation about the same thing for the same
  client replaces the pending card (`superseded`).
- **Confirming is the page's, as in ADR 0019 (refined from the first design).** The core does not execute a card: ADR 0019
  rejected that (the core would call plugins, ADR 0012, and the audit would name the assistant). The page makes the card's
  `request` as the consultant with `X-Alinha-Tenant: <card.organizationId>`. `TenantContext` accepts only a tenant of the token's
  claim (ADR 0002), the plugin's endpoint re-checks the operation's own permission in that client, filters by tenant and writes its
  own audit entry in **that client's trail**, in its own transaction (RNF04). A `navigate` card opens `/portfolio/<organizationId>/<page>`.
  A `write` endpoint never receives the tenant from the body.
- **Outcome report.** `POST /api/assistant/portfolio/conversations/{id}/actions/{actionId}/result` (`portfolio:read`, tenant-agnostic,
  `{outcome: executed|dismissed|failed, params?}`; `dismissed` is cancel) stores the card's final state once (a second report
  is `409`, which is the one-shot guarantee: the page reports once and never repeats the request) and audits
  `portfolio-assistant.action-<outcome>` in `core.portfolio_audit_event` in the same transaction, with the action id, the
  operation id and the client's id read from the **stored** card, never the request or the params. Cards are stored with the
  answer in `core.portfolio_message.actions` (`jsonb`, like `assistant_message.actions`, no personal value: ADR 0019).
- **Ambiguity.** The prompt (`question.v11`) tells the assistant to take the client from `clients_summary`, to ask which one
  when none is named or the name fits several, and never to propose for a guess; the core refuses a proposal without a valid
  `organization_id` anyway. A card never covers two clients.
- **Prompt.** `question.v11` is `question.v10` plus rules for the `propose_*` tools; v10 stays as published. The core sends
  `context.assistant.actions` with the operations offered (not filtered by a client's permissions, which are checked per client).
  The AI Service still has no business logic and no write access (RNF11).
- **Limits.** At most three proposals per answer (all clients together); no continuation after a card (`canContinue` is false);
  the answer is still checked like any other, with only the core's cards (no tag in the text is read).

## Consequences

- A consultant can register an asset or a risk, ask for AI roadmap suggestions or open a client's page from the general chat
  without opening the company first; every write is still a click, still the consultant's own request, and still audited in the
  client's trail.
- The portfolio trail records the outcome next to the conversation's other writes (ids and flags only), so a card can be
  traced from either side.
- A card that was confirmed and reported lost (the page closed between request and report) stays `pending`: the client's own trail
  shows the write, and a repeat of the same proposal replaces it.
- Tool slots: at most 64 tools per request (40 until ADR 0031) (the AI contract's limit): the proposal tools are kept and the read tools fill the rest.
