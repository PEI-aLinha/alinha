# ADR 0010 — Portfolio figures: one read-only pass per assigned tenant

- **Status:** proposed
- **Date:** 2026-12-02
- **Issues:** alinha-plugin-dashboard-reports#26 (read models), #23 (portfolio endpoint), alinha#217 (event consumers)
- **Refs:** ADR 0002 (tenant header), ADR 0006 ("Reading across tenants"), `docs/tenancy.md`, `docs/events.md`

## Context
The consultant's portfolio dashboard (`GET /api/dashboard-reports/portfolio`, `/portfolio/overview`) shows one line of
figures per client: coverage, open gaps, roadmaps waiting for validation, overdue actions, last assessment. ADR 0006
decided that portfolio endpoints carry no `X-Alinha-Tenant` and work on the token's `tenants` claim, never on a list
from the request. It left open *how* a plugin reads its own data for several tenants at once, when everything else
in the platform reads exactly one:

- The read models (dashboard-reports#2) are JPA entities on `TenantOwnedEntity`: Hibernate adds
  `tenant_id = <current tenant>` to every query, and a portfolio request has no current tenant.
- Plugins may not use raw SQL or JDBC (`docs/tenancy.md` rule 5, `TenantFilterBypassTest`), so one query with
  `tenant_id = any(:assigned)` is not available to them.
- `TenantContext.runAs` is refused inside any HTTP request, so the endpoint cannot loop over the tenants with it.
- The figures are written by event listeners, each in its own tenant (`runAs(event)`, `docs/tenancy.md` rule 4).

## Decision
- **Writes stay per tenant.** Listeners project each event in its own tenant, as today. Each read model row keeps
  its `tenant_id`; nothing is keyed by consultant.
- **Reads go tenant by tenant, through the core.** The core adds two things to `core.tenant`:
  - `TenantContext.assignedTenants()`: the token's `tenants` claim; empty for any role but `consultant`.
  - `AssignedTenantReads.readEach { ... }`: runs the block once per assigned tenant, **as that tenant** and in its
    own **read-only** transaction (PostgreSQL `READ ONLY`), and returns the results by tenant. It binds only tenants
    of the token's claim, only from a tenant-agnostic request (a thread without a request is refused), never inside a transaction.
- The portfolio endpoint is `@TenantAgnostic` and `@RequiresPermission("portfolio", "read")` (granted to
  `consultant` only). Inside `readEach` it uses the plugin's ordinary repositories, so Hibernate's tenant filter
  still guards every query and no raw SQL is needed.
- **The token is the authority.** A consultant removed from a client loses it at the next token refresh, without
  any event: no read model of "which consultant has which client" is kept or trusted for access.
- **No figure is invented.** A figure the read models cannot know yet is named in the entry's `unavailable` list
  (an additive, optional contract field) and the page shows "—" for it, never its placeholder `0`. Today that is
  `overdueActions`: roadmap action due dates live in the assessment plugin and no event carries them yet. The
  required integer fields stay as they are, so older clients keep working.

## Consequences
- (+) Tenant isolation rests on the platform guard (the tenant filter), not on a clause each query must remember.
- (+) A write by mistake fails in the database, not in review.
- (−) One transaction and a few queries per client per page view. Fine for tens of clients; for hundreds, add a
  core-owned summary table instead (and a new ADR).
- (−) The figures are as fresh as the last projected event. A failed listener leaves a client stale until its read
  models are rebuilt (dashboard-reports#26: replay from the event publication registry).

## Alternatives considered
- **One raw SQL query with `tenant_id = any(:assigned)` in the plugin:** fastest, but plugins may not use raw SQL,
  and isolation would rest on that clause instead of the platform guard.
- **The same query in the core:** the core would have to know each plugin's tables.
- **`runAs` per tenant from the endpoint:** refused inside a request on purpose (a handler could reach any tenant);
  `readEach` is the narrow version of it: only the token's tenants, only reads.
- **A per-consultant read model fed by `ConsultantAssigned`:** an admin can reassign a client in the identity
  provider with no event, so it would go stale and become a second, wrong source of access.
- **The page calls each client's endpoint with its `X-Alinha-Tenant`:** N requests per view, and every client
  endpoint would need a summary shape it does not otherwise need.
