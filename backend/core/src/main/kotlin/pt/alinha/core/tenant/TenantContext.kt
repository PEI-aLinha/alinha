package pt.alinha.core.tenant

import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId

/**
 * Tenant of the current request (RNF03). ALWAYS taken from the token, never from body/query:
 * client users have one tenant (`tenant_id` claim); a consultant picks one per request with
 * the `X-Alinha-Tenant` header, restricted to the organizations in the `tenants` claim.
 */
interface TenantContext {
    /** @throws IllegalStateException on a [TenantAgnostic] endpoint or outside a request / [runAs]. */
    fun current(): TenantId

    /**
     * Runs [block] as [tenantId], for work without a request (event listeners, jobs).
     * Must start OUTSIDE a transaction (a JPA session keeps the tenant it was opened with) and outside any
     * HTTP request, so a handler cannot switch tenant.
     * The whole block shares one new correlation id (see [CorrelationContext]).
     */
    fun <T> runAs(tenantId: TenantId, block: () -> T): T

    /**
     * Runs [block] as the event's tenant, with the event's correlation id, so events published inside [block]
     * continue the same chain. Use it in event listeners; same rules as the other [runAs].
     */
    fun <T> runAs(event: DomainEvent, block: () -> T): T

    /**
     * The organizations a consultant's token may act on (its `tenants` claim), for the portfolio endpoints that read
     * across them (ADR 0006, ADR 0010). Always from the token, never from the request (RNF03). Empty for a token
     * without the `consultant` role, and outside an authenticated request: only consultants read across tenants.
     * Filter every query with it (`tenant_id = any(:assigned)`) and answer an empty set without querying.
     *
     * Empty by default (no access), so other implementations, such as test fakes, need not know about it.
     */
    fun assignedTenants(): Set<TenantId> = emptySet()
}
