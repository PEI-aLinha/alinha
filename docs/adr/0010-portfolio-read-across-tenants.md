# ADR 0010 — The portfolio figures read the consultant's tenants in one query

- **Status:** proposed
- **Date:** 2026-12-02
- **Issues:** alinha-plugin-dashboard-reports#26 (read models), #23 (portfolio endpoint), alinha#217 (event consumers)
- **Refs:** ADR 0002 (tenant header), ADR 0006 ("Reading across tenants"), `docs/tenancy.md`, `docs/events.md`

## Context
The consultant's portfolio dashboard (`GET /api/dashboard-reports/portfolio`, `/portfolio/overview`) shows one line of
figures per client: coverage, open gaps, roadmaps waiting for validation, overdue actions, last assessment. ADR 0006
decided that portfolio endpoints carry no `X-Alinha-Tenant` and read the token's `tenants` claim through a new
`TenantContext.assignedTenants()`. It left open *how* a plugin reads its own data for many tenants at once, when
everything else in the platform reads exactly one:

- The read models (dashboard-reports#2) are JPA entities on `TenantOwnedEntity`: Hibernate adds
  `tenant_id = <current tenant>` to every query, and a portfolio request has no current tenant.
- `TenantContext.runAs` is refused inside any HTTP request, so the endpoint cannot loop over the tenants with it.
- The figures are written by event listeners, each in its own tenant (`runAs(event)`, `docs/tenancy.md` rule 4).

## Decision
- **Writes stay per tenant.** Listeners project each event in its own tenant, as today. Each read model row keeps
  its `tenant_id`; nothing is keyed by consultant.
- **One read across tenants, in one place.** The portfolio endpoint is `@TenantAgnostic` and
  `@RequiresPermission("portfolio", "read")` (granted to `consultant` only). It takes the set from
  `TenantContext.assignedTenants()` — the token's `tenants` claim, empty for any other role — and runs **one**
  read-only SQL query through `JdbcClient` over the plugin's **own schema only**, filtered by
  `tenant_id = any(:assigned)`. An empty set answers `{"items": []}` without querying.
- That query is the only code in the plugin that reads rows of more than one tenant. It lives in its own class
  (`PortfolioQuery`), never writes, never takes a tenant id from the request, and its test asserts that a tenant
  outside the token's claim is never returned, even with data.
- **The token is the authority.** A consultant removed from a client loses it at the next token refresh, without
  any event: no read model of "which consultant has which client" is kept or trusted for access.
- **No figure is invented.** A figure the read models cannot know yet is named in the entry's `unavailable` list
  (an additive, optional contract field) and the page shows "—" for it, never its placeholder `0`. Today that is
  `overdueActions`: roadmap action due dates live in the assessment plugin and no event carries them yet. The
  required integer fields stay as they are, so older clients keep working.

## Consequences
- (+) One query per page view, whatever the number of clients; the database does the filtering.
- (+) Tenant isolation does not depend on a list the page sends: the set always comes from the token.
- (−) The query bypasses Hibernate's tenant filter, so isolation rests on the `any(:assigned)` clause and its test
  instead of the platform guard. Review any change to `PortfolioQuery` with that in mind; no other class may follow
  this pattern without a new ADR.
- (−) The figures are as fresh as the last projected event. A failed listener leaves a client stale until its read
  models are rebuilt (dashboard-reports#26: replay from the event publication registry).

## Alternatives considered
- **`runAs` per tenant:** refused inside a request on purpose (a handler could reach any tenant). Moving it to a
  background job only to read is more machinery than one filtered query, and N transactions per page view.
- **A per-consultant read model fed by `ConsultantAssigned`:** an admin can reassign a client in the identity
  provider with no event, so it would go stale and become a second, wrong source of access.
- **The page calls each client's endpoint with its `X-Alinha-Tenant`:** N requests per view, and every client
  endpoint would need a summary shape it does not otherwise need.
