# 0028. The consultant's portfolio assistant

Status: accepted. Amended by [0029](0029-portfolio-assistant-retention-and-per-client-tools.md) (retention, per-client tools, source labels, streaming).

## Context

The assistant (ADR 0016, 0023) is tied to one organization: every conversation, tool and context section comes from
`TenantContext.current()`. A consultant managing several clients has no way to ask «which clients need me first?».
There is no `/portfolio` entry for it, and a question across clients cannot run as one tenant.

## Decision

A **read-only** assistant at `/portfolio/assistant`, for `portfolio:read`.

- **Own conversations.** `core.portfolio_conversation` / `core.portfolio_message` belong to the person (`owner_sub`) and
  have no `tenant_id`; every query names the owner, and another person's id is a plain 404. Retention follows ADR 0016.
- **Tenant-agnostic endpoints** (`@TenantAgnostic`, ADR 0010) under `/api/assistant/portfolio/conversations`. No
  `X-Alinha-Tenant`: the organizations are those of the token's `tenants` claim.
- **Tools** run on the request thread, outside a transaction, and bind one organization at a time through
  `AssignedTenantReads` (`readEach`, and the new `readOne`), each in its own read-only transaction with the ordinary
  tenant filter:
  - `clients_summary`: one line per client (name, id, conversations waiting, answers to review), at most 15.
  - `client_overview`: what the context providers say about ONE client. `organization_id` is required and the **core**
    checks it against `TenantContext.assignedTenants()`. Anything else (not a UUID, not in the claim, not existing) gets
    the same `invalid`, so existence is never revealed.
- **No mixing of clients.** Each call is its own section (`org:client-overview-2`), labelled with the client's name;
  the result starts with a note that the facts are that client's alone; the tool description says never to combine
  clients. Citations are accepted for each section id.
- **Redaction (RNF13).** Names, labels and facts pass the `Redactor` like any other context.
- **No actions, no handoff, no cards.** Writes stay per organization (ADR 0019): the page says «para registar algo, abra
  a empresa». The answer is checked with no proposals.
- **No tenant in the agent.** `PortfolioAssistantAgent` is the tool loop of ADR 0023 without a tenant; the AI Service's
  pacing after a 429 is keyed by the person.
- **Audit (RNF04).** `audit.audit_event` is per tenant and a portfolio request has none, so the portfolio's writes (conversation
  created or deleted, message sent) go to `core.portfolio_audit_event`: INSERT-only (trigger), same transaction, ids and flags,
  never text.

## Consequences

- A consultant can ask across clients without a way to read another consultant's clients or write anything.
- A second audit table exists; its retention is in ADR 0029 (actor pseudonymised after a year).
- Source labels of a stored answer keep the client's name since ADR 0029.
