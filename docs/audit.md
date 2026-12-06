# Audit trail (NFR04, NFR14)

Every write on tenant data is recorded in `audit.audit_event`, in the **same transaction** as the write.
If the business write rolls back, so does its audit entry, and the other way round.

## Recording a write in a plugin

Inject `pt.alinha.core.audit.AuditTrail` and call it from the `@Transactional` service method that writes:

```kotlin
@Transactional
fun rename(id: UUID, name: String) {
    val asset = assets.findById(id) ?: throw NotFound()
    asset.name = name
    audit.record("asset.rename", "asset", id.toString(), mapOf("fields" to listOf("name")))
}
```

- `record` outside a transaction throws `IllegalTransactionStateException`.
- Never pass the tenant or the user: the tenant comes from `TenantContext`, the actor from the token
  (`sub`, or `system` for jobs and event listeners running under `TenantContext.runAs`).
  `system` is reserved (`UserDirectory.SYSTEM_SUBJECT`): the API rejects a token whose `sub` is `system` with 401,
  so an entry with that actor was always written by the platform, never by a person (#79). Which job or listener
  acted goes in `details`, not in the actor.
- `action` is `<entity>.<verb>` (`assessment.answer`, `roadmap.validate`).
- `details` holds ids and the names of changed fields. **Never** secrets, tokens, document content or
  personal data beyond ids. It is returned as-is by `GET /api/audit/events` to everyone with `audit:read`,
  including the client's Designated Officer, so treat it as visible to the client.

## What is not audited: read models

A plugin that keeps read models built from other plugins' domain events (dashboard-reports#2: `assessment_summary`,
`risk_entry`, `evidence_entry`, `consultant_assignment`) does **not** record its projections in the audit trail:

- the write that produced the event was already audited, in the same transaction, by the plugin that published it;
- a projection carries no user input: it copies ids, dates and figures from the event;
- the rows are derived data that a replay of the events can rebuild, so they are not a record of their own.

Any other write of such a plugin (a setting, a decision, anything a person does) is audited as usual. The exemption
is stated in the projector's KDoc (`ReadModelProjector`), so a reviewer can check that nothing else uses it.

## AI-generated content (NFR14)

When the write stores or publishes something the AI drafted, pass its provenance:

```kotlin
audit.record("roadmap.draft", "roadmap", roadmapId, provenance = draft.provenance())
```

The model, prompt version, sources and generation date are stored in their own columns (all four or none).

## Reading the history

- Inside the backend: `pt.alinha.core.audit.AuditHistory.find(filter, pageable)`, current tenant only.
- HTTP: `GET /api/audit/events?entityType=&entityId=&actor=&from=&to=&page=&pageSize=` (`audit:read`,
  consultant and Designated Officer; `listAuditEvents` in `contracts/openapi/alinha.yaml`). With `audit:read`
  alone (Designated Officer) both `entityType` and `entityId` are required: the history of one record whose id the
  caller knows. The whole trail, or every record of a type, also needs `audit:read-all` (consultant only).
  Without it, a request missing either parameter is a 403 (#222).
  **Known gap:** the endpoint does not ask the owning plugin whether the caller may see that record. A Designated
  Officer who knows or guesses an id can read its history, such as a risk before the roadmap is validated, or
  entries with predictable ids (`provider_credential` uses the provider id), even without the plugin permission (#319).
  `from`/`to` are
  ISO-8601 instants (`from` inclusive, `to` exclusive), `from` after `to` is a 400. Newest first, `pageSize`
  20 by default and at most 100, like every list in the contract.
- `actor` is a `sub` or `system`, never a name. To show who did it, resolve the actors of the page with
  `pt.alinha.core.identity.UserDirectory.names(...)` in the backend, or `useUserNames` from `@alinha/plugin-sdk`
  (`POST /api/users/names`) in the frontend: `system` is "Sistema", a deleted account or anyone outside the
  organization is "Utilizador removido" (#204).

### Who sees which history (#222)

- **Per-record history** ("Histórico" tab of a record's drawer, e.g. a risk or an asset): everyone with `audit:read`,
  so the consultant and, in the client area, the Designated Officer. Show the tab only when
  `useHost().can('audit', 'read')`; the analyst never sees it. Query one record
  (`?entityType=<type>&entityId=<id>`), and only for a record the page already got from its own plugin endpoint, so
  the UI follows the plugin's visibility rules (a risk's history only once the register is released to the client).
- **The full "Histórico" page** (every change in the organization, filters by person and date; US09) is
  **consultant-only**: a consultant menu entry, never in the client area.
- The backend enforces the split between the two: listing needs `audit:read-all` (consultant only), and `audit:read`
  alone must name one record. It does not check that the caller may see that record, so the visibility rule above is
  the UI's only: a Designated Officer who knows or guesses an id can still read its history (known gap, #319).

## Append-only guarantees

- The app connects as `alinha_app`, which has only `SELECT, INSERT` on `audit.audit_event`.
  Flyway runs as the schema owner (`db.migration-username` in OpenBao).
- A trigger rejects `UPDATE`, `DELETE` and `TRUNCATE` for any role, the owner included. It is a guard against
  mistakes, not against the owner or a superuser: they can still `ALTER TABLE ... DISABLE TRIGGER`. Keep the
  owner credentials out of the app (they are only `db.migration-username`/`-password` in OpenBao).
- Anonymising personal data after one year (NFR15) will run under its own role, never `alinha_app`.

Dev: the `alinha_app` role is created with `LOGIN` by `deploy/postgres/init/` only on a **fresh** volume.
On an older volume the core migration creates it instead, as a fallback without `LOGIN`, and the app then
fails at startup with a password authentication error for `alinha_app`. Fix it once, either way:

- reset the volume: `docker compose -f deploy/docker-compose.dev.yml down -v && docker compose -f deploy/docker-compose.dev.yml up -d`
- or keep the data: `docker compose -f deploy/docker-compose.dev.yml exec postgres psql -U alinha -d alinha -c "alter role alinha_app login password 'alinha_app'"`

## Writes outside the database

Provider credentials (`TenantSecretStore`) live in OpenBao, outside the database transaction. The store records
`tenant_secret.put` / `tenant_secret.delete` (provider only, never the secret) in this order:

1. audit entry (not committed yet), 2. OpenBao call, 3. commit.

- OpenBao fails: the transaction rolls back, nothing changed, nothing recorded.
- The commit fails after OpenBao succeeded: the change is not in the audit trail. The store logs it as `ERROR`
  with tenant, provider and action, so it can be reconciled.
