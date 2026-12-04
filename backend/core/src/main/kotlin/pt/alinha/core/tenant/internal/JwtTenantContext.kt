package pt.alinha.core.tenant.internal

import org.springframework.orm.jpa.EntityManagerHolder
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.context.request.RequestAttributes
import org.springframework.web.context.request.RequestContextHolder
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import java.util.UUID

@Component
class JwtTenantContext : TenantContext {
    private val scoped = ThreadLocal<TenantId>()

    override fun current(): TenantId =
        currentOrNull() ?: error("No tenant: use a tenant-scoped endpoint or TenantContext.runAs")

    internal fun currentOrNull(): TenantId? =
        scoped.get() ?: requestTenant()

    private fun requestTenant(): TenantId? =
        RequestContextHolder.getRequestAttributes()
            ?.getAttribute(TENANT_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST) as? TenantId

    override fun <T> runAs(tenantId: TenantId, block: () -> T): T {
        // Any HTTP request, tenant-agnostic ones included: otherwise a handler could reach any tenant's data.
        check(RequestContextHolder.getRequestAttributes() == null) {
            "runAs is not allowed inside an HTTP request: it would let the request reach another tenant"
        }
        return bind(tenantId, block)
    }

    /**
     * Binds a tenant that was **just created** for the caller, inside its own request (ADR 0004). Safe because the
     * tenant has no data yet and belongs to the caller. Only [TenantProvisioner] may use it.
     */
    internal fun <T> runAsNewTenant(tenantId: TenantId, block: () -> T): T {
        check(requestTenant() == null) { "Cannot provision a tenant from a tenant-scoped request" }
        return bind(tenantId, block)
    }

    /**
     * Binds the tenant of an invitation the caller is accepting, inside its own request (ADR 0007). The caller has no
     * tenant yet, and the block only marks the invitation as used and records it. Only [TenantMembershipService] may
     * use it.
     */
    internal fun <T> runAsInvitedTenant(tenantId: TenantId, block: () -> T): T {
        check(requestTenant() == null) { "Cannot accept an invitation from a tenant-scoped request" }
        return bind(tenantId, block)
    }

    /**
     * Binds one of the consultant's own organizations (the token's `tenants` claim) for a portfolio read, inside a
     * tenant-agnostic request (ADR 0010). Safe because the tenant comes from the token, as with `X-Alinha-Tenant`.
     * Only [AssignedTenantReader] may use it, with a read-only transaction.
     */
    internal fun <T> runAsAssignedTenant(tenantId: TenantId, block: () -> T): T {
        // A thread without a request (async, scheduled) may still carry a propagated authentication: not enough.
        check(RequestContextHolder.getRequestAttributes() != null) { "Reads across tenants need an HTTP request" }
        check(requestTenant() == null) { "Cannot read across tenants from a tenant-scoped request" }
        check(tenantId in assignedTenants()) { "Organization not assigned to this consultant" }
        return bind(tenantId, block)
    }

    private fun <T> bind(tenantId: TenantId, block: () -> T): T {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "runAs must start outside a transaction: the open JPA session keeps its tenant"
        }
        // Open-session-in-view binds a session for the whole request, with no transaction: it would keep its tenant too.
        check(TransactionSynchronizationManager.getResourceMap().values.none { it is EntityManagerHolder }) {
            "runAs must start without an open JPA session (spring.jpa.open-in-view must stay false)"
        }
        val previous = scoped.get()
        scoped.set(tenantId)
        try {
            // A job keeps one correlation id for all its work; runAs(event) replaces it with the event's.
            return CorrelationScope.runWith(CorrelationScope.currentOrNull() ?: UUID.randomUUID(), block)
        } finally {
            if (previous == null) scoped.remove() else scoped.set(previous)
        }
    }

    override fun <T> runAs(event: DomainEvent, block: () -> T): T =
        runAs(event.tenantId) { CorrelationScope.runWith(event.correlationId, block) }

    override fun assignedTenants(): Set<TenantId> = consultantTenantIds(SecurityContextHolder.getContext().authentication)
}