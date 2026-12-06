package pt.alinha.core.aigateway.internal

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

data class NewAiRequest(
    val id: UUID,
    val tenantId: UUID,
    val task: String,
    val requestedBy: String,
    val entityType: String,
    val entityId: String,
    /** The redacted AI Service request, as JSON. */
    val body: String,
    val maxAttempts: Int,
)

/** A request the retrier claimed: [claim] identifies this run, so a run whose lease ended cannot finish it. */
data class ClaimedAiRequest(
    val id: UUID,
    val tenantId: UUID,
    val task: String,
    val requestedBy: String,
    val entityType: String,
    val entityId: String,
    val body: String,
    val failures: Int,
    val maxAttempts: Int,
    val claim: UUID,
    /** How long ago the request was queued, by the database clock. */
    val ageMillis: Long,
)

/** A request as its tenant sees it. Never the body. */
data class AiRequestState(
    val id: UUID,
    val task: String,
    val requestedBy: String,
    val entityType: String,
    val entityId: String,
    val status: String,
    val failures: Int,
    val draft: String?,
    val failure: String?,
    val finishedAt: Instant?,
)

/**
 * Raw SQL on purpose: the retrier reads across tenants, so tenant_id is stamped/filtered by hand here
 * (core only, see TenantFilterBypassTest and docs/tenancy.md). Times come from the database clock.
 */
@Repository
class AiRequestRepository(private val jdbc: JdbcClient) {

    /** @return the id, or null when an open request for the same tenant, plugin, entity and task already exists. */
    fun insert(request: NewAiRequest): UUID? =
        jdbc.sql(
            """
              insert into core.ai_request (id, tenant_id, task, requested_by, entity_type, entity_id, body, max_attempts)
              values (:id, :tenant, :task, :requestedBy, :entityType, :entityId, cast(:body as jsonb), :maxAttempts)
              on conflict (tenant_id, requested_by, entity_type, entity_id, task)
                  where status in ('pending', 'running') do nothing
              returning id
              """.trimIndent(),
        )
            .param("id", request.id)
            .param("tenant", request.tenantId)
            .param("task", request.task)
            .param("requestedBy", request.requestedBy)
            .param("entityType", request.entityType)
            .param("entityId", request.entityId)
            .param("body", request.body)
            .param("maxAttempts", request.maxAttempts)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    /**
     * Replaces the body of the open request for the same tenant, plugin, entity and task when [request] brings a
     * different one, so the draft that comes is for the newest context. A running one goes back to pending, due at
     * once: its run loses the claim and can no longer finish it. @return its id, or null when there is nothing to
     * replace (none open, or the same body).
     */
    fun replaceOpenBody(request: NewAiRequest): UUID? =
        jdbc.sql(
            """
              update core.ai_request
              set body = cast(:body as jsonb), status = 'pending', claim = null,
                  next_attempt_at = case when status = 'running' then now() else next_attempt_at end
              where tenant_id = :tenant and requested_by = :requestedBy and entity_type = :entityType
                and entity_id = :entityId and task = :task and status in ('pending', 'running')
                and body is distinct from cast(:body as jsonb)
              returning id
              """.trimIndent(),
        )
            .param("tenant", request.tenantId)
            .param("requestedBy", request.requestedBy)
            .param("entityType", request.entityType)
            .param("entityId", request.entityId)
            .param("task", request.task)
            .param("body", request.body)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    /** The open request for the same tenant, plugin, entity and task as [request], if any. */
    fun findOpenId(request: NewAiRequest): UUID? =
        jdbc.sql(
            """
              select id from core.ai_request
              where tenant_id = :tenant and requested_by = :requestedBy and entity_type = :entityType
                and entity_id = :entityId and task = :task and status in ('pending', 'running')
              """.trimIndent(),
        )
            .param("tenant", request.tenantId)
            .param("requestedBy", request.requestedBy)
            .param("entityType", request.entityType)
            .param("entityId", request.entityId)
            .param("task", request.task)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    /**
     * Claims the oldest due request (pending, or running with its lease over) for [leaseMillis]; rows another
     * instance holds are skipped. Taking a running request back counts as a failure: its run died (the instance
     * stopped during the call) or could not store its outcome, and either may happen again, so it must reach
     * max_attempts instead of being sent forever. Must run inside a transaction, which should commit at once: the call to the AI
     * Service happens after it, with no transaction open.
     */
    fun claimDue(leaseMillis: Long): ClaimedAiRequest? {
        val claim = UUID.randomUUID()
        return jdbc.sql(
            """
              update core.ai_request
              set status = 'running', claim = :claim, next_attempt_at = now() + :lease * interval '1 millisecond',
                  failures = failures + (status = 'running')::int
              where id = (
                  select id from core.ai_request
                  where status in ('pending', 'running') and next_attempt_at <= now()
                  order by next_attempt_at, created_at
                  limit 1
                  for update skip locked
              )
              returning id, tenant_id, task, requested_by, entity_type, entity_id, body::text as body, failures,
                        max_attempts, claim, (extract(epoch from now() - created_at) * 1000)::bigint as age_ms
              """.trimIndent(),
        )
            .param("claim", claim)
            .param("lease", leaseMillis)
            .query { rs, _ -> mapClaimed(rs) }
            .optional()
            .orElse(null)
    }

    /** @return false when [claim] is no longer the request's run (its lease ended and another run took it). */
    fun complete(id: UUID, claim: UUID, draft: String): Boolean =
        jdbc.sql(
            """
              update core.ai_request
              set status = 'completed', draft = cast(:draft as jsonb), body = null, claim = null, last_error = null,
                  finished_at = now()
              where id = :id and claim = :claim and status = 'running'
              """.trimIndent(),
        ).param("id", id).param("claim", claim).param("draft", draft).update() == 1

    fun fail(id: UUID, claim: UUID, failure: String, error: String, counted: Boolean): Boolean =
        jdbc.sql(
            """
              update core.ai_request
              set status = 'failed', failure = :failure, last_error = :error, body = null, claim = null,
                  failures = failures + :counted, finished_at = now()
              where id = :id and claim = :claim and status = 'running'
              """.trimIndent(),
        )
            .param("id", id)
            .param("claim", claim)
            .param("failure", failure)
            .param("error", error)
            .param("counted", if (counted) 1 else 0)
            .update() == 1

    /** Back to pending after [delayMillis]; [counted] adds one to the failures (an open circuit does not). */
    fun retryLater(id: UUID, claim: UUID, error: String, delayMillis: Long, counted: Boolean): Boolean =
        jdbc.sql(
            """
              update core.ai_request
              set status = 'pending', claim = null, last_error = :error, failures = failures + :counted,
                  next_attempt_at = now() + :delay * interval '1 millisecond'
              where id = :id and claim = :claim and status = 'running'
              """.trimIndent(),
        )
            .param("id", id)
            .param("claim", claim)
            .param("error", error)
            .param("counted", if (counted) 1 else 0)
            .param("delay", delayMillis)
            .update() == 1

    /** Only a request [requestedBy] queued: a plugin never reads another plugin's draft. */
    fun findState(id: UUID, tenantId: UUID, requestedBy: String): AiRequestState? =
        jdbc.sql(
            """
              select id, task, requested_by, entity_type, entity_id, status, failures, draft::text as draft, failure,
                     finished_at
              from core.ai_request where id = :id and tenant_id = :tenant and requested_by = :requestedBy
              """.trimIndent(),
        )
            .param("id", id)
            .param("tenant", tenantId)
            .param("requestedBy", requestedBy)
            .query { rs, _ ->
                AiRequestState(
                    id = rs.getObject("id", UUID::class.java),
                    task = rs.getString("task"),
                    requestedBy = rs.getString("requested_by"),
                    entityType = rs.getString("entity_type"),
                    entityId = rs.getString("entity_id"),
                    status = rs.getString("status"),
                    failures = rs.getInt("failures"),
                    draft = rs.getString("draft"),
                    failure = rs.getString("failure"),
                    finishedAt = rs.getTimestamp("finished_at")?.toInstant(),
                )
            }
            .optional()
            .orElse(null)

    private fun mapClaimed(rs: ResultSet) = ClaimedAiRequest(
        id = rs.getObject("id", UUID::class.java),
        tenantId = rs.getObject("tenant_id", UUID::class.java),
        task = rs.getString("task"),
        requestedBy = rs.getString("requested_by"),
        entityType = rs.getString("entity_type"),
        entityId = rs.getString("entity_id"),
        body = rs.getString("body"),
        failures = rs.getInt("failures"),
        maxAttempts = rs.getInt("max_attempts"),
        claim = rs.getObject("claim", UUID::class.java),
        ageMillis = rs.getLong("age_ms"),
    )
}
