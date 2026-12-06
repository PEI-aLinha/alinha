package pt.alinha.core.jobs.internal

import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.jobs.JobError
import pt.alinha.core.jobs.JobFailed
import pt.alinha.core.tenant.CorrelationContext
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

/**
 * A job stays `published` forever if the worker dies after taking it, or if its result is lost (alinha#86). Past its
 * type's timeout (`alinha.jobs.timeouts.<type>`, else `alinha.jobs.watchdog.default-timeout`) the job is published
 * again with the next attempt number while attempts are left, and failed with [JobError.TIMEOUT] on the last one.
 *
 * Like [DeadJobNotifier], each job gets its own `runAs(tenant)` and transaction, so the audit entry and `JobFailed`
 * commit with the change. A result that arrives later is ignored by [JobResultHandler]: its attempt is no longer the
 * job's, or the job is already finished.
 */
@Component
class JobWatchdog(
    private val outbox: JobOutboxRepository,
    private val tenants: TenantContext,
    private val correlation: CorrelationContext,
    private val tx: TransactionTemplate,
    private val audit: AuditTrail,
    private val events: ApplicationEventPublisher,
    private val json: JsonMapper,
    private val properties: JobsProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * Jobs that could not be expired in the last round. They sit out the next one, so jobs that fail every time (a
     * tenant `runAs` refuses, a broken row) cannot fill every batch and keep the others waiting; then they are tried
     * again. Rounds run one at a time (fixed delay), so a plain reference is enough.
     */
    @Volatile private var failedLastRound: Set<UUID> = emptySet()

    @Scheduled(fixedDelayString = "\${alinha.jobs.watchdog.poll-interval-ms:30000}")
    fun poll() {
        if (properties.watchdog.enabled) checkOnce()
    }

    /** @return jobs retried or failed in this round. A job that fails sits out the next round, then is tried again. */
    fun checkOnce(): Int {
        val timeouts = properties.timeouts.mapValues { it.value.toMillis() }
        val stale = outbox.findTimedOut(
            timeouts, properties.watchdog.defaultTimeout.toMillis(), properties.watchdog.batchSize, skip = failedLastRound,
        )
        val failed = mutableSetOf<UUID>()
        val expired = stale.count { job ->
            try {
                tenants.runAs(TenantId(job.tenantId)) { tx.execute { expire(job) } == true }
            } catch (e: RuntimeException) {
                log.error("Could not time out job {} ({}), trying again after the next round", job.id, job.type, e)
                failed += job.id
                false
            }
        }
        failedLastRound = failed
        return expired
    }

    private fun expire(seen: OutboxJob): Boolean {
        // Locked again: a result may have been applied since the job was read.
        val job = outbox.lockForResult(seen.id) ?: return false
        if (job.status != "published" || job.attempt != seen.attempt) return false
        val error = "${JobError.TIMEOUT}: no result for attempt ${job.attempt} within ${properties.timeoutFor(job.type)}"
        if (job.attempt < job.maxAttempts) {
            val relay = properties.relay
            outbox.scheduleRetry(job.id, error, publishBackoff(job.attempt, relay.backoffBase, relay.backoffMax).toMillis())
            record(job, "retried")
        } else {
            val document = mapOf("error" to mapOf("code" to JobError.TIMEOUT_ERROR.code, "message" to JobError.TIMEOUT_ERROR.message))
            outbox.markFailed(job.id, json.writeValueAsString(document), error)
            record(job, "failed")
            events.publishEvent(
                JobFailed(
                    TenantId(job.tenantId), job.correlationId ?: correlation.current(), Instant.now(), job.id, job.type, job.requestedBy,
                    job.attempt, JobError.TIMEOUT_ERROR,
                ),
            )
        }
        return true
    }

    private fun record(job: OutboxJob, outcome: String) {
        audit.record(
            action = "job.timed_out",
            entityType = "job",
            entityId = job.id.toString(),
            details = mapOf("type" to job.type, "version" to job.version, "attempt" to job.attempt, "outcome" to outcome),
        )
    }
}
