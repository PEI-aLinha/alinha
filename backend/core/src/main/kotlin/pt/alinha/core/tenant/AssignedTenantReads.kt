package pt.alinha.core.tenant

import pt.alinha.pluginapi.TenantId

/**
 * Reads for a portfolio endpoint, across the organizations in the consultant's token (ADR 0006, ADR 0010). Each
 * organization is read as itself, with the ordinary JPA queries and their tenant filter, so a plugin never needs raw
 * SQL across tenants (`docs/tenancy.md`, rule 5).
 */
interface AssignedTenantReads {
    /**
     * Runs [block] once per organization of [TenantContext.assignedTenants] (the token's `tenants` claim; never a list
     * from the request), as that tenant and in its own **read-only** transaction, and returns the results by tenant.
     * A write in [block] fails. Empty, without running [block], when the token has no assigned tenants (any role but
     * `consultant`).
     *
     * Call it from a `@TenantAgnostic` endpoint (a portfolio endpoint has no `X-Alinha-Tenant`), outside any
     * transaction. On a thread without an HTTP request (async, scheduled) it is refused. One small query per client: a consultant has tens of clients, not thousands.
     */
    fun <T> readEach(block: () -> T): Map<TenantId, T>

    /**
     * Runs [block] as the one organization [tenant], read-only like [readEach]. [tenant] must be in
     * [TenantContext.assignedTenants]: the caller checks it first (and answers its own generic error); here a tenant
     * outside the token is refused with an [IllegalArgumentException], whatever it is.
     */
    fun <T> readOne(tenant: TenantId, block: () -> T): T
}
