package pt.alinha.core.tenant.internal

import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.core.tenant.AssignedTenantReads
import pt.alinha.pluginapi.TenantId

/** [AssignedTenantReads]: binds each assigned tenant in turn ([JwtTenantContext.runAsAssignedTenant]). */
@Component
class AssignedTenantReader(
    private val tenants: JwtTenantContext,
    transactions: PlatformTransactionManager,
) : AssignedTenantReads {
    // Read-only all the way to the connection, so PostgreSQL itself refuses a write (BEGIN READ ONLY).
    private val readOnly = TransactionTemplate(transactions).apply { isReadOnly = true }

    override fun <T> readEach(block: () -> T): Map<TenantId, T> =
        tenants.assignedTenants().associateWith { tenant -> readAs(tenant, block) }

    override fun <T> readOne(tenant: TenantId, block: () -> T): T {
        require(tenant in tenants.assignedTenants()) { "Organization not assigned to this consultant" }
        return readAs(tenant, block)
    }

    private fun <T> readAs(tenant: TenantId, block: () -> T): T =
        tenants.runAsAssignedTenant(tenant) {
            @Suppress("UNCHECKED_CAST") // execute returns null only when block does, and T allows it then
            readOnly.execute { block() } as T
        }
}
