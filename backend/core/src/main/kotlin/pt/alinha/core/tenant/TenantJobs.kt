package pt.alinha.core.tenant

import pt.alinha.pluginapi.TenantId

/**
 * Scheduled work that visits every organization, such as the deadline reminders (notifications#5): the "time"
 * actor, with no request and no event to take a tenant from. A plugin cannot list tenants itself (its queries only
 * see the current tenant, docs/tenancy.md), so the core does it and binds each one in turn.
 */
interface TenantJobs {
    /**
     * Runs [block] once per organization, as that tenant ([TenantContext.runAs]) and with a new correlation id for
     * each, even when the caller already has one. Call it from a `@Scheduled` method, outside any HTTP request,
     * transaction and JPA session; [block] opens its own transactions, so each organization commits or rolls back
     * alone.
     *
     * A failure (any [Exception], checked ones included) in one organization's [block] is logged and does not stop the others: the
     * result names the ones that failed, so the caller can count them. An [Error] (out of memory, ...) ends the whole
     * run, and so does an interruption (a shutdown): [InterruptedException] is rethrown with the thread's interrupt
     * flag set, and no further organization starts. Blocks run one after the other, on the caller's thread.
     */
    fun forEachTenant(block: (TenantId) -> Unit): Set<TenantId>
}
