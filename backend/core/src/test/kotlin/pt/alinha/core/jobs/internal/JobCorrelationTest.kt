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
import pt.alinha.core.jobs.JobCompleted
import pt.alinha.core.jobs.JobDispatcher
import pt.alinha.core.jobs.JobFailed
import pt.alinha.core.jobs.internal.RedisJobStreams.Companion.RESULT
import pt.alinha.core.jobs.internal.RedisJobStreams.Companion.RESULTS_ATTEMPTS
import pt.alinha.core.jobs.internal.RedisJobStreams.Companion.RESULTS_DLQ
import pt.alinha.core.jobs.internal.RedisJobStreams.Companion.RESULTS_STREAM
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.internal.CorrelationScope
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

/**
 * A request can be traced through its job to the result (alinha#121): the correlation id of the request that called
 * dispatch() is kept with the job, and JobCompleted / JobFailed carry it instead of a new one.
 */
@RecordApplicationEvents
@SpringBootTest(
    classes = [JobsTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = ["alinha.jobs.relay.max-publish-failures=1"],
)
class JobCorrelationTest {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) = JobsInfrastructure.register(registry)
    }

    @Autowired private lateinit var dispatcher: JobDispatcher
    @Autowired private lateinit var relay: OutboxRelay
    @Autowired private lateinit var consumer: JobResultConsumer
    @Autowired private lateinit var notifier: DeadJobNotifier
    @Autowired private lateinit var watchdog: JobWatchdog
    @Autowired private lateinit var streams: RedisJobStreams
    @Autowired private lateinit var tenants: TenantContext
    @Autowired private lateinit var tx: TransactionTemplate
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var redis: StringRedisTemplate
    @Autowired private lateinit var json: JsonMapper
    @Autowired private lateinit var events: ApplicationEvents

    private val tenant = TenantId(UUID.randomUUID())
    private val request = UUID.randomUUID()
    private val ops get() = redis.opsForStream<String, String>()

    @BeforeEach
    fun clean() {
        jdbc.update("delete from core.job_outbox")
        redis.delete(listOf(RESULTS_STREAM, RESULTS_DLQ, RESULTS_ATTEMPTS, COLLECT_STREAM))
        streams.ensureResultsGroup()
    }

    /** Dispatches inside a request that has correlation id [request], then publishes it. */
    private fun dispatchedByRequest(): UUID =
        CorrelationScope.runWith(request) { dispatcher.dispatchAs(tenants, tx, tenant, collectRequest()) }
            .also { relay.relayOnce() }

    private fun send(id: UUID, status: String) {
        val body = linkedMapOf<String, Any?>(
            "jobId" to id.toString(), "type" to "evidence.collect", "version" to 1,
            "tenantId" to tenant.value.toString(), "attempt" to 1, "status" to status,
        )
        if (status == "completed") body["result"] = emptyMap<String, Any>()
        else body += mapOf("retryable" to false, "error" to mapOf("code" to "boom", "message" to "boom"))
        body["finishedAt"] = Instant.now().toString()
        ops.add(RESULTS_STREAM, mapOf(RESULT to json.writeValueAsString(body)))
        consumer.consumeOnce()
    }

    @Test
    fun `the correlation id of the dispatching request is kept with the job`() {
        val id = dispatchedByRequest()

        val stored = jdbc.queryForObject("select correlation_id from core.job_outbox where id = ?", UUID::class.java, id)
        assertThat(stored).isEqualTo(request)
    }

    @Test
    fun `JobCompleted carries the correlation id of the request that dispatched the job`() {
        val id = dispatchedByRequest()

        send(id, "completed")

        val completed = events.stream(JobCompleted::class.java).filter { it.jobId == id }.toList().single()
        assertThat(completed.correlationId).isEqualTo(request)
    }

    @Test
    fun `JobFailed from a worker failure carries it too`() {
        val id = dispatchedByRequest()

        send(id, "failed")

        val failed = events.stream(JobFailed::class.java).filter { it.jobId == id }.toList().single()
        assertThat(failed.correlationId).isEqualTo(request)
    }

    @Test
    fun `JobFailed from a timeout carries it too`() {
        val id = dispatchedByRequest()
        jdbc.update("update core.job_outbox set max_attempts = 1, published_at = now() - interval '1 day' where id = ?", id)

        watchdog.checkOnce()

        val failed = events.stream(JobFailed::class.java).filter { it.jobId == id }.toList().single()
        assertThat(failed.correlationId).isEqualTo(request)
    }

    @Test
    fun `JobFailed for a dead job carries it too`() {
        val id = CorrelationScope.runWith(request) { dispatcher.dispatchAs(tenants, tx, tenant, collectRequest()) }
        jdbc.update("update core.job_outbox set status = 'dead' where id = ?", id)

        notifier.notifyOnce()

        val failed = events.stream(JobFailed::class.java).filter { it.jobId == id }.toList().single()
        assertThat(failed.correlationId).isEqualTo(request)
    }

    @Test
    fun `a job stored before the correlation id was kept still gets an id`() {
        val id = dispatchedByRequest()
        jdbc.update("update core.job_outbox set correlation_id = null where id = ?", id)

        send(id, "completed")

        val completed = events.stream(JobCompleted::class.java).filter { it.jobId == id }.toList().single()
        assertThat(completed.correlationId).isNotEqualTo(request)
    }
}
