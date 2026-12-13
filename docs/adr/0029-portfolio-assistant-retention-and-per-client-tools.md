# ADR 0029 — The portfolio assistant: retention, per-client tools and never mixing clients

- **Status:** accepted; amends ADR 0028

## Context

ADR 0028 left four things open: the portfolio conversations and their audit table had no retention, the assistant could
read only two things about a client, a stored answer lost the client's name in its source labels, and the question had
no streamed progress. A consultant's questions also tempt the model to merge facts of different clients.

## Decision

- **Retention of conversations.** `PortfolioRetention` (a `@Scheduled` job, `alinha.assistant.portfolio-retention`,
  180 days by default, cron `alinha.assistant.portfolio-retention-cron`, 03:45 Europe/Lisbon) deletes the portfolio
  conversations with no activity for that long; their messages go with them (`on delete cascade`). They belong to a person,
  so one query covers every owner. The deletion is audited in the same transaction, as actor `system`, by counts only
  (`conversations`, `messages`, `olderThanDays`): never an owner, a topic or a text.
- **Retention of `core.portfolio_audit_event` (consistent with ADR 0013).** The entry stays, the actor is pseudonymised
  after a year, with the same pepper and hash as `audit.audit_event`, so a person has one pseudonym in both trails. The
  table stays INSERT-only for the application: the DELETE trigger is unchanged and the UPDATE trigger now allows one
  exception, `alinha_audit_admin` changing `actor` (and only to `anon-<32 hex>`). The application calls
  `core.anonymise_portfolio_actors(older_than, pepper, batch)`, a SECURITY DEFINER function owned by that role that
  refuses anything younger than a year. `AuditAnonymiser` runs it daily after `audit.anonymise_actors`. Nothing is deleted.
- **Per-client tools.** Every read-only `AssistantTool` of the core and the plugins is offered to the portfolio assistant
  as `client_<name>`, with a required `organization_id` first. The **core** checks the id against
  `TenantContext.assignedTenants()` (the token's claim) and answers a generic `invalid` for anything else; then it runs the tool
  as that client in a read-only transaction (`AssignedTenantReads.readOne`) with that client's permissions
  (`AssistantCaller.can`, a tool the consultant may not use is `denied`), and no subject. Each result is its own section,
  labelled with the client's name and starting with the note that its facts are that client's alone. Tools about the person
  themselves (`list_my_tasks`, `get_task`, `list_assigned_questions`, `explain_assigned_question`, `list_my_notifications`)
  are not offered: they mean nothing without a person's own data. Tools never carry personal params (the registry refuses
  them), so no people reach the model. At most 64 tools are offered (40 until ADR 0031) (the AI contract's limit).
- **Never mixing clients (AI Service).** The core sends `context.assistant = {role: consultant, area: portfolio}` and the AI
  Service answers with the new prompt `question.v10`: the consultant's `question.v9` prompt plus a rule to always name the
  client of each fact, never merge, add up or compare different clients unless asked, and say what it has not seen for a
  client rather than assume it. `question.v9` is untouched; the version is recorded as the draft's provenance. The eval
  has a scenario with two clients (`portfolio-nao-misturar-clientes`).
- **Stored answers keep the client's name.** `core.portfolio_message.source_labels` holds the label each source had when
  the answer was given (`Dados de um cliente: Acme, Lda.`), in the order of `sources`. An older row (empty array) falls back
  to the tool's own label. The labels were already redacted when the section was built (RNF13).
- **Streaming.** `POST /api/assistant/portfolio/conversations/{id}/messages/stream` (`portfolio:read`) sends `status`
  events (`consulting`, with the tool's own text and a step number) and ends with one `message` or one `error`, like ADR
  0020. The plain endpoint stays as the fallback. The page uses the shell's shared `Progress` and stream code.

## Consequences

- A conversation is gone after 180 idle days, and a person's pseudonym replaces their sub in the portfolio audit after a year.
- A new read tool in any plugin reaches the portfolio assistant with no further work, subject to the consultant's
  permission in each client. A tool that is about the signed-in person must be added to `OWN_DATA_TOOLS` in `PortfolioTools`.
- Per-client facts cost one read-only transaction per call, as in `client_overview`.
