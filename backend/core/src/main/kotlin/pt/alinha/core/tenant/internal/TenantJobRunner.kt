package pt.alinha.core.tenant.internal

import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.context.request.RequestContextHolder
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.TenantJobs
import pt.alinha.pluginapi.TenantId
import java.util.UUID

/**
 * [TenantJobs] over `core.tenant`, which has one row per organization (ADR 0004). Plain SQL, since the list of
 * tenants is the one read that no tenant filter can make; every block then runs through [TenantContext.runAs], which
 * refuses an HTTP request or an open transaction.
 */
@Component
class TenantJobRunner(
    private val jdbc: JdbcClient,
    private val tenants: TenantContext,
) : TenantJobs {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun forEachTenant(block: (TenantId) -> Unit): Set<TenantId> {
        // Checked once here, so a misuse fails the call instead of being logged as every tenant's failure.
        check(RequestContextHolder.getRequestAttributes() == null) { "forEachTenant is for scheduled work, not a request" }
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "forEachTenant must start outside a transaction" }
        return organizations().filterTo(linkedSetOf()) { tenant ->
            try {
                tenants.runAs(tenant) { block(tenant) }
                false
            } catch (e: Exception) {
                // Exception, not RuntimeException: Kotlin code may throw a checked one (an IOException) too.
                log.error("Scheduled work failed for tenant {}; the other tenants go on", tenant.value, e)
                true
            }
        }
    }

    private fun organizations(): List<TenantId> =
        jdbc.sql("select id from core.tenant order by created_at, id")
            .query(UUID::class.java).list().filterNotNull().map(::TenantId)
}
