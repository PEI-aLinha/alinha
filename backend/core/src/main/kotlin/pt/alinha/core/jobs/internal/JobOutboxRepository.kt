package pt.alinha.core.jobs.internal

import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.Instant
import java.util.UUID

data class NewOutboxJob(
    val id: UUID,
    val tenantId: UUID,
    val type: String,
    val version: Int,
    val requestedBy: String,
    val envelope: String,
    val maxAttempts: Int,
    val idempotencyKey: String?,
    /** Of the request that dispatches the job; carried by the events that end it. */
    val correlationId: UUID? = null,
)

data class OutboxJob(
    val id: UUID,
    val tenantId: UUID,
    val type: String,
    val version: Int,
    val requestedBy: String,
    val envelope: String,
    val attempt: Int,
    val publishFailures: Int,
    val status: String,
    val maxAttempts: Int,
    /** Null for a job stored before alinha#121. */
    val correlationId: UUID? = null,
)

/** A job as its tenant sees it; [document] is the worker's last result (job-result.v1) once the job has finished. */
data class OutboxJobState(
    val id: UUID,
    val type: String,
    val status: String,
    val attempt: Int,
    val document: String?,
    val finishedAt: Instant?,
)

/** The queue as a whole, for the metrics (alinha#87). */
data class QueueStats(
    val pending: Long,
    val published: Long,
    val dead: Long,
    /** Pending jobs whose publish has failed at least once: Redis is refusing them. */
    val publishFailing: Long,
    val oldestPendingAgeSeconds: Double,
)

/** [oldestDue]: how long the oldest pending job that is due has waited to be published (zero when none is due). */
data class OutboxStats(val pending: Long, val oldestDue: java.time.Duration, val failing: Long, val dead: Long)

/**
 * Raw SQL on purpose: the relay reads across tenants, so tenant_id is stamped/filtered by hand here
 * (core only, see TenantFilterBypassTest and docs/tenancy.md).
 */
@Repository
class JobOutboxRepository(private val jdbc: JdbcClient) {

    /** @return the id, or null when (tenant, type, requestedBy, idempotencyKey) already exists. */
    fun insert(job: NewOutboxJob): UUID? =
        jdbc.sql(
            """
              insert into core.job_outbox
                (id, tenant_id, type, version, requested_by, envelope, max_attempts, idempotency_key, correlation_id)
              values (:id, :tenant, :type, :version, :requestedBy, cast(:envelope as jsonb), :maxAttempts, :key, :correlation)
              on conflict on constraint job_outbox_idempotency do nothing
              returning id
              """.trimIndent(),
        )
            .param("id", job.id)
            .param("tenant", job.tenantId)
            .param("type", job.type)
            .param("version", job.version)
            .param("requestedBy", job.requestedBy)
            .param("envelope", job.envelope)
            .param("maxAttempts", job.maxAttempts)
            .param("key", job.idempotencyKey)
            .param("correlation", job.correlationId)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    fun findIdByIdempotencyKey(tenantId: UUID, type: String, requestedBy: String, key: String): UUID? =
        jdbc.sql(
            """
              select id from core.job_outbox
              where tenant_id = :tenant and type = :type and requested_by = :requestedBy and idempotency_key = :key
              """.trimIndent(),
        )
            .param("tenant", tenantId)
            .param("type", type)
            .param("requestedBy", requestedBy)
            .param("key", key)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    /** Locks due pending jobs; rows another relay holds are skipped. Must run inside a transaction. */
    fun lockDuePending(limit: Int): List<OutboxJob> =
        jdbc.sql(
            """
              $SELECT_JOB
              where status = 'pending' and next_attempt_at <= now()
              order by next_attempt_at, created_at
              limit :limit
              for update skip locked
              """.trimIndent(),
        ).param("limit", limit).query(::mapJob).list()

    fun markPublished(id: UUID) {
        jdbc.sql("update core.job_outbox set status = 'published', published_at = now(), last_error = null where id = :id")
            .param("id", id)
            .update()
    }

    /** Uses the database clock, the same one lockDuePending compares against. */
    fun markPublishFailed(id: UUID, error: String, retryInMillis: Long, dead: Boolean) {
        jdbc.sql(
            """
              update core.job_outbox
              set publish_failures = publish_failures + 1,
                  last_error       = :error,
                  next_attempt_at  = now() + :delay * interval '1 millisecond',
                  status           = :status
              where id = :id
              """.trimIndent(),
        )
            .param("id", id)
            .param("error", error)
            .param("delay", retryInMillis)
            .param("status", if (dead) "dead" else "pending")
            .update()
    }

    /** Redis outage: retry later without counting a failure, so the row never ends `dead` because of it. */
    fun deferPublish(id: UUID, error: String, retryInMillis: Long) {
        jdbc.sql(
            """
              update core.job_outbox
              set last_error      = :error,
                  next_attempt_at = now() + :delay * interval '1 millisecond'
              where id = :id
              """.trimIndent(),
        )
            .param("id", id)
            .param("error", error)
            .param("delay", retryInMillis)
            .update()
    }

    fun findDeadUnnotified(limit: Int): List<OutboxJob> =
        jdbc.sql("$SELECT_JOB where status = 'dead' and finished_at is null order by created_at limit :limit")
            .param("limit", limit)
            .query(::mapJob)
            .list()

    /**
     * Up to [limit] `published` jobs past their type's timeout ([timeouts], in ms; [defaultMillis] for any other type),
     * the most overdue first, across all types in one query: a type with many late jobs cannot keep another type's out
     * of the batch. Jobs in [skip] are left out (the watchdog's way to give others a turn after a job fails to expire).
     */
    fun findTimedOut(timeouts: Map<String, Long>, defaultMillis: Long, limit: Int, skip: Collection<UUID> = emptyList()): List<OutboxJob> {
        val timeout = "coalesce((select t.millis from unnest(cast(:types as text[]), cast(:millis as bigint[])) as t(type, millis) " +
            "where t.type = job_outbox.type), :defaultMillis) * interval '1 millisecond'"
        return jdbc.sql(
            "$SELECT_JOB where status = 'published' and published_at + $timeout < now() " +
                "${if (skip.isEmpty()) "" else "and id not in (:skip) "}order by published_at + $timeout limit :limit",
        ).param("types", timeouts.keys.toTypedArray())
            .param("millis", timeouts.values.toTypedArray())
            .param("defaultMillis", defaultMillis)
            .param("limit", limit)
            .apply { if (skip.isNotEmpty()) param("skip", skip.toList()) }
            .query(::mapJob).list()
    }

    /**
     * Deletes up to [limit] finished jobs (`completed`, `failed`, or `dead` once its JobFailed went out) that ended more
     * than [olderThanMillis] ago. Jobs in flight are never touched. @return rows deleted.
     */
    fun deleteFinishedBefore(olderThanMillis: Long, limit: Int): Int =
        jdbc.sql(
            """
              delete from core.job_outbox where id in (
                select id from core.job_outbox
                where status in ('completed', 'failed', 'dead') and finished_at is not null
                  and finished_at < now() - :millis * interval '1 millisecond'
                order by finished_at limit :limit
              )
              """.trimIndent(),
        ).param("millis", olderThanMillis).param("limit", limit).update()

    /** Counts across every tenant: no tenant data leaves it, only numbers. */
    fun queueStats(): QueueStats =
        jdbc.sql(
            """
              select count(*) filter (where status = 'pending')                          as pending,
                     count(*) filter (where status = 'published')                        as published,
                     count(*) filter (where status = 'dead')                             as dead,
                     count(*) filter (where status = 'pending' and publish_failures > 0) as failing,
                     coalesce(extract(epoch from now() - min(created_at) filter (where status = 'pending')), 0) as oldest
              from core.job_outbox
              """.trimIndent(),
        ).query { rs, _ ->
            QueueStats(
                pending = rs.getLong("pending"),
                published = rs.getLong("published"),
                dead = rs.getLong("dead"),
                publishFailing = rs.getLong("failing"),
                oldestPendingAgeSeconds = rs.getDouble("oldest"),
            )
        }.single()

    /** @return true for exactly one caller, so JobFailed is emitted once even with several instances. */
    fun markNotified(id: UUID): Boolean =
        jdbc.sql("update core.job_outbox set finished_at = now() where id = :id and status = 'dead' and finished_at is null")
            .param("id", id)
            .update() == 1

    /**
     * Locks one job to apply a worker result. Waits (no SKIP LOCKED) while the relay holds the row, so a result that
     * arrives before the relay commits `published` is applied after it, not lost. Must run inside a transaction.
     */
    fun lockForResult(id: UUID): OutboxJob? =
        jdbc.sql("$SELECT_JOB where id = :id for update").param("id", id).query(::mapJob).optional().orElse(null)

    /** Stores the worker's result [document] (job-result.v1) and ends the job. */
    fun markCompleted(id: UUID, document: String) {
        finish(id, "completed", document, error = null)
    }

    fun markFailed(id: UUID, document: String, error: String) {
        finish(id, "failed", document, error)
    }

    private fun finish(id: UUID, status: String, document: String, error: String?) {
        jdbc.sql(
            """
              update core.job_outbox
              set status      = :status,
                  result      = cast(:document as jsonb),
                  last_error  = :error,
                  finished_at = now()
              where id = :id
              """.trimIndent(),
        )
            .param("id", id)
            .param("status", status)
            .param("document", document)
            .param("error", error)
            .update()
    }

    /**
     * Back to `pending` with the next attempt number; the relay publishes it again after the delay. Publish failures
     * count per attempt, so the new one starts from zero.
     */
    fun scheduleRetry(id: UUID, error: String, retryInMillis: Long) {
        jdbc.sql(
            """
              update core.job_outbox
              set status           = 'pending',
                  attempt          = attempt + 1,
                  publish_failures = 0,
                  published_at     = null,
                  last_error       = :error,
                  next_attempt_at  = now() + :delay * interval '1 millisecond'
              where id = :id
              """.trimIndent(),
        )
            .param("id", id)
            .param("error", error)
            .param("delay", retryInMillis)
            .update()
    }

    /** What the metrics and the health check read; one query over the whole table, served by its indexes. */
    fun stats(): OutboxStats =
        jdbc.sql(
            """
              select count(*) filter (where status = 'pending')                                  as pending,
                     coalesce(extract(epoch from now() - min(next_attempt_at)
                         filter (where status = 'pending' and next_attempt_at <= now())), 0)     as oldest_due_seconds,
                     count(*) filter (where status = 'pending' and publish_failures > 0)         as failing,
                     count(*) filter (where status = 'dead')                                     as dead
              from core.job_outbox
              """.trimIndent(),
        )
            .query { rs, _ ->
                OutboxStats(
                    pending = rs.getLong("pending"),
                    oldestDue = java.time.Duration.ofSeconds(rs.getDouble("oldest_due_seconds").toLong()),
                    failing = rs.getLong("failing"),
                    dead = rs.getLong("dead"),
                )
            }
            .single()

    /**
     * One cheap round trip that needs write access: an UPDATE matching no row. PostgreSQL refuses it on a read-only
     * standby or with default_transaction_read_only before looking at any row, where `select 1` would pass.
     * @return false when the database cannot be reached or cannot take writes.
     */
    fun acceptsWrites(): Boolean = try {
        jdbc.sql("update core.job_outbox set id = id where false").update()
        true
    } catch (e: DataAccessException) {
        false
    }

    /** Filtered by [tenantId] here: this is the read plugins reach through JobResults. */
    fun findState(id: UUID, tenantId: UUID): OutboxJobState? =
        jdbc.sql(
            """
              select id, type, status, attempt, result::text as document, finished_at
              from core.job_outbox
              where id = :id and tenant_id = :tenant
              """.trimIndent(),
        )
            .param("id", id)
            .param("tenant", tenantId)
            .query { rs, _ ->
                OutboxJobState(
                    id = rs.getObject("id", UUID::class.java),
                    type = rs.getString("type"),
                    status = rs.getString("status"),
                    attempt = rs.getInt("attempt"),
                    document = rs.getString("document"),
                    finishedAt = rs.getTimestamp("finished_at")?.toInstant(),
                )
            }
            .optional()
            .orElse(null)

    private fun mapJob(rs: java.sql.ResultSet, @Suppress("UNUSED_PARAMETER") row: Int) = OutboxJob(
        id = rs.getObject("id", UUID::class.java),
        tenantId = rs.getObject("tenant_id", UUID::class.java),
        type = rs.getString("type"),
        version = rs.getInt("version"),
        requestedBy = rs.getString("requested_by"),
        envelope = rs.getString("envelope"),
        attempt = rs.getInt("attempt"),
        publishFailures = rs.getInt("publish_failures"),
        status = rs.getString("status"),
        maxAttempts = rs.getInt("max_attempts"),
        correlationId = rs.getObject("correlation_id", UUID::class.java),
    )

    private companion object {
        const val SELECT_JOB =
            "select id, tenant_id, type, version, requested_by, envelope::text as envelope, attempt, publish_failures, " +
                    "status, max_attempts, correlation_id from core.job_outbox"
    }
}
