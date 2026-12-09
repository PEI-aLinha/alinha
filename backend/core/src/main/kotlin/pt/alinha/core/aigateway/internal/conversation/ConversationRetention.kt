package pt.alinha.core.aigateway.internal.conversation

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.TenantJobs
import java.time.Clock
import java.time.Duration

/**
 * Deletes conversations with no activity for [retention] (180 days by default, GDPR storage limitation, ADR 0016).
 * Each organization runs as itself ([TenantJobs]) so the audit event lands in its trail, and the JPA queries only see the current
 * one, so the delete names the current tenant. The messages go with each conversation (`on delete cascade`).
 */
@Component
class ConversationRetention(
    private val jobs: TenantJobs,
    private val tenants: TenantContext,
    private val conversations: ConversationRepository,
    private val audit: AuditTrail,
    private val tx: TransactionOperations,
    @Value("\${alinha.assistant.retention:180d}") private val retention: Duration,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(cron = "\${alinha.assistant.retention-cron:0 30 3 * * *}", zone = "Europe/Lisbon")
    fun run() {
        val failed = jobs.forEachTenant { purgeCurrent() }
        if (failed.isNotEmpty()) log.warn("Assistant retention failed for {} organizations; retried on the next run", failed.size)
    }

    /** Deletes the current tenant's expired conversations (inside `runAs`, outside a transaction); returns how many. */
    fun purgeCurrent(): Int = tx.execute {
        val count = conversations.deleteInactiveSince(tenants.current().value, clock.instant().minus(retention))
        if (count > 0) audit.record(Conversations.EXPIRED, Conversations.ENTITY, "expired", mapOf("count" to count))
        count
    } ?: 0
}
