# Tenant isolation (RNF03)

No tenant can read or write another tenant's data. The tenant always comes from the token.

## Where the tenant comes from

| User | Source | Rule |
|---|---|---|
| Designated Officer (`responsible`), Analyst | `tenant_id` claim | one tenant; `X-Alinha-Tenant`, if sent, must match it |
| Consultant | `X-Alinha-Tenant` header | required; must be one of the `tenants` claim (assigned organizations) |

A token with the `consultant` role follows the consultant rules even if it also has a client role
(e.g. `responsible`) and a `tenant_id` claim: `X-Alinha-Tenant` is required and `tenant_id` is ignored.

Never read the tenant from the body or the query string.

| Situation | Answer |
|---|---|
| Consultant without `X-Alinha-Tenant`, or a header that is not a UUID | 400 |
| Organization not assigned to the consultant, client user asking for another tenant, token without tenant | 403 |

## Keycloak contract (realm `alinha`)

- User attribute `tenant_id` → access token claim `tenant_id` (UUID as a string), for client users.
- Multivalued user attribute `tenants` → access token claim `tenants` (list of UUIDs), for consultants.
  A new organization is added to one consultant's `tenants` automatically (organization#5) through
  `core.tenant.ConsultantAssignment`: the members of the `consultants` group are the pool, the one with the fewest
  organizations is chosen, and `core.consultant_assignment` records it. It takes effect on the consultant's next token
  refresh (ADR 0002).

The BFF forwards `X-Alinha-Tenant` to the app unchanged.

## New organizations (ADR 0004)

A self-registered account has the `registrant` role and no tenant. The organization plugin registers the
organization through `core.tenant.TenantProvisioning.provisionForCurrentUser { tenantId -> ... }`:

- The caller must be a `registrant` with no `tenant_id`/`tenants` claim and not a consultant (otherwise 403/409).
- `core.tenant` gets one row per account (`owner_subject` unique), so a repeated or concurrent registration is a 409.
- One registration per account at a time, across instances: a PostgreSQL advisory lock on the account is held until
  the transaction and any Keycloak undo have finished. A registration that finds it held gets 503 `REGISTRATION_BUSY`.
- The block runs **as the new tenant**, in one transaction with the `tenant.provisioned` audit entry. This is the
  only tenant switch allowed inside a request, and only for a tenant created in that same call; `runAs` stays
  refused (rule 6 below).
- Last, the account gets `tenant_id` and `responsible` in Keycloak. A Keycloak failure rolls everything back; a
  commit failure afterwards undoes the Keycloak change.
- The caller's token is stale until it is refreshed (BFF, #14).
- Refusals carry a `code` in their Problem Details body and, when waiting helps, `Retry-After`. Nothing global
  renders them, so the calling plugin returns `e.body` with `e.headers` from its `@ExceptionHandler` (see
  `TenantProvisioning`).

## Analysts joining by invitation (ADR 0007)

The organization plugin invites analysts through `core.tenant.TenantMembership`. The core owns the invitation
secrets (`core.invitation`, SHA-256 hash only) and the one step a plugin cannot take: giving an account a tenant.

- `invite(email)` (current tenant): single use, valid for `alinha.invitations.ttl` (7 days). Inviting the same email
  again revokes the pending invitation, so it is also how an invitation is sent again.
- `acceptForCurrentUser(token)` from a `@TenantAgnostic` endpoint: the invitee first creates an account through the
  normal Keycloak registration (verified email, TOTP), so it is a `registrant` with no tenant. The invitation's email
  must equal the token's verified `email`. Like provisioning, it runs as the invitation's tenant in one transaction
  with the `tenant.invitation-accepted` audit entry, takes the same account lock, and sets `tenant_id` and `analyst`
  in Keycloak last. A Keycloak failure rolls back and leaves the invitation usable.
- An account that joined by invitation cannot register an organization, and an account that registered one cannot
  accept an invitation, even with a stale `registrant` token: both check the database.
- `members()` lists the accounts whose `tenant_id` is the current tenant. `removeAnalyst(subject)` removes an analyst
  (never the Designated Officer), gives the account `registrant` back and ends its sessions. The invitation it joined
  with is marked as left, so the account may later accept another invitation or register an organization.
- The core checks the tenant, not the role: the organization plugin's `@RequiresPermission` decides who may invite
  and remove (the Designated Officer).

## How it is enforced


1. `TenantResolutionInterceptor` resolves the tenant for every endpoint, after the RBAC check.
   An endpoint with no tenant data (e.g. `/api/plugins`) opts out with `@TenantAgnostic`.
2. Entities holding tenant data extend `TenantOwnedEntity`. Hibernate's `@TenantId` fills
   `tenant_id` on insert and adds `tenant_id = ?` to every JPA/HQL query, bulk updates included.
3. A JPA session opened without a tenant (e.g. Spring Data validating `@Query` at startup) reads
   nothing, and any insert of a `TenantOwnedEntity` from it fails.

4. Plugins may not use raw JDBC (`JdbcTemplate`/`JdbcOperations`, `JdbcClient`, `SimpleJdbcInsert`/`Call`,
   `DataSource`, `Connection`, `Statement`, `DriverManager`), native queries (`@Query(nativeQuery = true)`, `@NativeQuery`,
   `EntityManager.createNativeQuery`) or `Session.doWork`/`doReturningWork`, which skip the tenant filter.
   `TenantFilterBypassTest` (ArchUnit) fails the build when a plugin does, and checks its rules against known
   bypasses so they cannot go silent. Raw SQL that really is needed lives in the core and filters by `tenant_id`
   by hand. There is no database-level backstop (no RLS).
5. The request tenant is bound to the request thread. Work handed to another thread (`@Async`, executors,
   `CompletableFuture`, virtual threads, `Callable`/`DeferredResult`) has **no tenant**: reads return nothing
   and inserts fail. It fails closed, but that work must set the tenant itself (see rule 4 for plugin authors).
6. `runAs` is refused inside any HTTP request (`@TenantAgnostic` endpoints included), so a handler cannot
   switch to another tenant. The one exception is `AssignedTenantReads` (ADR 0010): only the tenants of the
   consultant's own token, only from a tenant-agnostic request, only in a read-only transaction.
7. A blank `X-Alinha-Tenant` counts as absent. The nil UUID (`00000000-…`) is never a tenant: it is rejected in
   the header (400) and ignored in the claims (403).

Tests: `TenantResolutionTest`, `JwtTenantContextTest`, `TenantFilterBypassTest`, `TenantResolutionWebTest`, `TenantIsolationIntegrationTest` (real PostgreSQL).

## Rules for plugin authors

1. Every table with tenant data has `tenant_id uuid not null` and an index on it:

   ```sql
   create table organization.organization_profile (
       id         uuid primary key,
       tenant_id  uuid not null,
       name       text not null
   );
   create index organization_profile_tenant_idx on organization.organization_profile (tenant_id);
   ```

2. Its entity extends `pt.alinha.core.tenant.TenantOwnedEntity`. Do not set `tenantId` yourself.
3. Endpoints get the tenant automatically through `TenantContext.current()`. Use `@TenantAgnostic` only
   for endpoints that touch no tenant data.
4. Work without a request (event listeners, jobs, `@Async` code): wrap it in
   `tenantContext.runAs(event) { tx.execute { ... } }` (it also keeps the event's correlation id, see
   `docs/events.md`; jobs without an event use `runAs(tenantId)`), started **outside** any transaction (a JPA
   session keeps the tenant it was opened with). `@ApplicationModuleListener` and `@Transactional` listeners
   open the transaction before your code runs, so `runAs` fails there: use a plain
   `@Async @TransactionalEventListener` and open the transaction inside `runAs`. `TenantIsolationIntegrationTest`
   has a working example (`FixtureNoteListener`).
   Scheduled work that must visit every organization (the "time" actor, e.g. deadline reminders) has no event to
   take a tenant from and cannot list tenants itself: call `core.tenant.TenantJobs.forEachTenant { ... }` from the
   `@Scheduled` method. It runs the block once per organization of `core.tenant`, as that tenant, outside any
   transaction (open your own inside), and a failure in one organization does not stop the others.
5. **Native SQL and raw JDBC are not filtered**, so `TenantFilterBypassTest` bans them in plugins.
   Use JPA/HQL. If a case truly needs raw SQL, ask for it in the core and add a cross-tenant test.
6. A portfolio endpoint (consultant, no `X-Alinha-Tenant`, ADR 0006) is `@TenantAgnostic` and reads through
   `AssignedTenantReads.readEach { ... }`: the block runs once per organization of the token's `tenants` claim,
   as that tenant, in a read-only transaction, with your ordinary repositories (ADR 0010). Never loop over tenant
   ids yourself.
7. Provider credentials go through `pluginapi.TenantSecretStore`, which also takes the tenant from
   `TenantContext`: call it from a tenant-scoped request or inside `runAs`, never with a tenant id.
