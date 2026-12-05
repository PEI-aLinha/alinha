package pt.alinha.core.jobs.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.core.jobs.JobDispatcher
import pt.alinha.core.jobs.JobError
import pt.alinha.core.jobs.JobFailed
import pt.alinha.core.jobs.JobResults
import pt.alinha.core.jobs.JobStatus
import pt.alinha.core.jobs.internal.RedisJobStreams.Companion.RESULT
import pt.alinha.core.jobs.internal.RedisJobStreams.Companion.RESULTS_ATTEMPTS
import pt.alinha.core.jobs.internal.RedisJobStreams.Companion.RESULTS_DLQ
import pt.alinha.core.jobs.internal.RedisJobStreams.Companion.RESULTS_STREAM
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

/**
 * The watchdog (alinha#86): a job that stays `published` because its worker died, or its result was lost, is retried
 * or failed. `evidence.collect` has a longer timeout of its own (2h), every other type the default (10 min).
 */
@RecordApplicationEvents
@SpringBootTest(
    classes = [JobsTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = [
        "alinha.jobs.watchdog.default-timeout=10m",
        "alinha.jobs.timeouts[evidence.collect]=2h",
        "alinha.jobs.results.max-result-bytes=2000",
    ],
)
class JobWatchdogTest {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) = JobsInfrastructure.register(registry)
    }

    @Autowired private lateinit var dispatcher: JobDispatcher
    @Autowired private lateinit var relay: OutboxRelay
    @Autowired private lateinit var consumer: JobResultConsumer
    @Autowired private lateinit var watchdog: JobWatchdog
    @Autowired private lateinit var streams: RedisJobStreams
    @Autowired private lateinit var tenants: TenantContext
    @Autowired private lateinit var tx: TransactionTemplate
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var redis: StringRedisTemplate
    @Autowired private lateinit var json: JsonMapper
    @Autowired private lateinit var results: JobResults
    @Autowired private lateinit var events: ApplicationEvents
    @Autowired private lateinit var properties: JobsProperties

    private val tenant = TenantId(UUID.randomUUID())
    private val ops get() = redis.opsForStream<String, String>()

    @BeforeEach
    fun clean() {
        jdbc.update("delete from core.job_outbox")
        redis.delete(listOf(RESULTS_STREAM, RESULTS_DLQ, RESULTS_ATTEMPTS, COLLECT_STREAM))
        streams.ensureResultsGroup()
    }

    private fun published(): UUID = dispatcher.dispatchAs(tenants, tx, tenant, collectRequest()).also { relay.relayOnce() }

    /** The job was published [minutes] ago. */
    private fun publishedAgo(id: UUID, minutes: Int) =
        jdbc.update("update core.job_outbox set published_at = now() - ? * interval '1 minute' where id = ?", minutes, id)

    private fun row(id: UUID) = jdbc.queryForMap("select status, attempt, last_error, published_at from core.job_outbox where id = ?", id)

    private fun setType(id: UUID, type: String) = jdbc.update("update core.job_outbox set type = ? where id = ?", type, id)

    private fun setMaxAttempts(id: UUID, max: Int) = jdbc.update("update core.job_outbox set max_attempts = ? where id = ?", max, id)

    private fun auditActions(id: UUID) = jdbc.queryForList(
        "select action from audit.audit_event where entity_id = ? and tenant_id = ? order by occurred_at", String::class.java,
        id.toString(), tenant.value,
    )

    private fun failedEvents(id: UUID) = events.stream(JobFailed::class.java).filter { it.jobId == id }.toList()

    private fun resultEntry(id: UUID, attempt: Int, padding: Int = 0) = mapOf(
        RESULT to json.writeValueAsString(
            linkedMapOf(
                "jobId" to id.toString(), "type" to "evidence.collect", "version" to 1,
                "tenantId" to tenant.value.toString(), "attempt" to attempt, "status" to "completed",
                "result" to mapOf("padding" to "x".repeat(padding)), "finishedAt" to Instant.now().toString(),
            ),
        ),
    )

    @Test
    fun `a published job within its timeout is left alone`() {
        val id = published()
        publishedAgo(id, 5)
        setType(id, "other.type")

        assertThat(watchdog.checkOnce()).isZero()

        assertThat(row(id)["status"]).isEqualTo("published")
    }

    @Test
    fun `a job past the default timeout with attempts left goes back to pending for another attempt`() {
        val id = published()
        setType(id, "other.type")
        publishedAgo(id, 11)

        assertThat(watchdog.checkOnce()).isEqualTo(1)

        val job = row(id)
        assertThat(job["status"]).isEqualTo("pending")
        assertThat(job["attempt"]).isEqualTo(2)
        assertThat(job["published_at"]).isNull()
        assertThat(job["last_error"] as String).startsWith(JobError.TIMEOUT)
        assertThat(auditActions(id)).contains("job.timed_out")
        assertThat(failedEvents(id)).isEmpty()
    }

    @Test
    fun `a job past its timeout on the last attempt fails with the timeout error and JobFailed is emitted once`() {
        val id = published()
        setType(id, "other.type")
        setMaxAttempts(id, 1)
        publishedAgo(id, 11)

        assertThat(watchdog.checkOnce()).isEqualTo(1)
        assertThat(watchdog.checkOnce()).isZero()

        assertThat(row(id)["status"]).isEqualTo("failed")
        val job = tenants.runAs(tenant) { checkNotNull(results.find(id)) }
        assertThat(job.status).isEqualTo(JobStatus.FAILED)
        assertThat(job.error).isEqualTo(JobError.TIMEOUT_ERROR)
        assertThat(failedEvents(id).map { it.error }).containsExactly(JobError.TIMEOUT_ERROR)
        assertThat(auditActions(id)).containsOnlyOnce("job.timed_out")
    }

    @Test
    fun `the timeout of a type with dots in its name is bound as configured`() {
        assertThat(properties.timeouts).containsKey("evidence.collect")
    }

    @Test
    fun `a type with its own timeout is judged by it, not by the default`() {
        val id = published() // evidence.collect: 2 h
        publishedAgo(id, 30)

        assertThat(watchdog.checkOnce()).isZero()
        publishedAgo(id, 121)
        assertThat(watchdog.checkOnce()).isEqualTo(1)

        assertThat(row(id)["status"]).isEqualTo("pending")
    }

    @Test
    fun `pending, completed and failed jobs are never timed out`() {
        val done = published().also { jdbc.update("update core.job_outbox set status = 'completed' where id = ?", it) }
        val pending = dispatcher.dispatchAs(tenants, tx, tenant, collectRequest()) // not relayed: stays pending
        listOf(pending, done).forEach { setType(it, "other.type"); jdbc.update("update core.job_outbox set created_at = now() - interval '1 day', published_at = now() - interval '1 day' where id = ?", it) }

        assertThat(watchdog.checkOnce()).isZero()

        assertThat(row(pending)["status"]).isEqualTo("pending")
        assertThat(row(done)["status"]).isEqualTo("completed")
    }

    @Test
    fun `a late result for a job that already failed on timeout is ignored`() {
        val id = published()
        setMaxAttempts(id, 1)
        publishedAgo(id, 121)
        watchdog.checkOnce()
        ops.add(RESULTS_STREAM, resultEntry(id, attempt = 1))

        consumer.consumeOnce()

        assertThat(row(id)["status"]).isEqualTo("failed")
        assertThat(failedEvents(id)).hasSize(1)
    }

    @Test
    fun `a late result for an attempt that was retried on timeout is ignored`() {
        val id = published()
        publishedAgo(id, 121)
        watchdog.checkOnce() // attempt 2 now

        ops.add(RESULTS_STREAM, resultEntry(id, attempt = 1))
        consumer.consumeOnce()

        val job = row(id)
        assertThat(job["status"]).isEqualTo("pending")
        assertThat(job["attempt"]).isEqualTo(2)
    }

    @Test
    fun `a result over max-result-bytes fails its job with result_too_large instead of waiting for the timeout`() {
        val id = published()
        val entry = resultEntry(id, attempt = 1, padding = 5_000)

        ops.add(RESULTS_STREAM, entry)
        consumer.consumeOnce()

        val job = tenants.runAs(tenant) { checkNotNull(results.find(id)) }
        assertThat(job.status).isEqualTo(JobStatus.FAILED)
        assertThat(job.error).isEqualTo(JobError.RESULT_TOO_LARGE_ERROR)
        assertThat(failedEvents(id).map { it.error.code }).containsExactly(JobError.RESULT_TOO_LARGE)
        val dead = ops.range(RESULTS_DLQ, org.springframework.data.domain.Range.unbounded()).orEmpty()
        assertThat(dead).hasSize(1)
        assertThat(dead.single().value).doesNotContainKey(RESULT) // the oversized field is still never kept
    }

    @Test
    fun `an oversized result that names a job of another tenant does not touch it`() {
        val id = published()
        val entry = resultEntry(id, attempt = 1, padding = 5_000)
        val forged = mapOf(RESULT to entry.getValue(RESULT).replace(tenant.value.toString(), UUID.randomUUID().toString()))

        ops.add(RESULTS_STREAM, forged)
        consumer.consumeOnce()

        assertThat(row(id)["status"]).isEqualTo("published")
    }

    @Test
    fun `an oversized result whose leading fields are not readable leaves its job to the watchdog`() {
        val id = published()
        ops.add(RESULTS_STREAM, mapOf(RESULT to "x".repeat(5_000)))

        consumer.consumeOnce()

        assertThat(row(id)["status"]).isEqualTo("published")
    }
}
