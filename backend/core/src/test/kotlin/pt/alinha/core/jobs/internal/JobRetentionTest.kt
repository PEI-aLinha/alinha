package pt.alinha.core.jobs.internal

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.domain.Range
import org.springframework.data.redis.connection.stream.RecordId
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.core.jobs.JobDispatcher
import pt.alinha.core.jobs.internal.RedisJobStreams.Companion.RESULTS_DLQ
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.TenantId
import java.time.Instant
import java.util.UUID

/** alinha#87: the outbox does not grow forever, and the queue can be watched. */
@SpringBootTest(
    classes = [JobsTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = ["alinha.jobs.retention.finished-after=30d", "alinha.jobs.retention.dead-letters-after=7d", "alinha.jobs.retention.batch-size=2"],
)
class JobRetentionTest {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) = JobsInfrastructure.register(registry)
    }

    @Autowired private lateinit var dispatcher: JobDispatcher
    @Autowired private lateinit var retention: JobRetention
    @Autowired private lateinit var metrics: JobMetrics
    @Autowired private lateinit var tenants: TenantContext
    @Autowired private lateinit var tx: TransactionTemplate
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var redis: StringRedisTemplate

    private val tenant = TenantId(UUID.randomUUID())

    @BeforeEach
    fun clean() {
        jdbc.update("delete from core.job_outbox")
        redis.delete(RESULTS_DLQ)
        metrics.invalidate()
    }

    private fun job(status: String, finishedDaysAgo: Int? = null, createdMinutesAgo: Int = 0): UUID =
        dispatcher.dispatchAs(tenants, tx, tenant, collectRequest()).also {
            jdbc.update(
                """update core.job_outbox set status = ?, created_at = now() - ? * interval '1 minute',
                   finished_at = case when ?::int is null then null else now() - ?::int * interval '1 day' end where id = ?""",
                status, createdMinutesAgo, finishedDaysAgo, finishedDaysAgo, it,
            )
        }

    private fun exists(id: UUID) = jdbc.queryForObject("select count(*) from core.job_outbox where id = ?", Int::class.java, id) == 1

    @Test
    fun `finished jobs older than the retention are deleted, in batches, and newer ones stay`() {
        val old = listOf(job("completed", 31), job("failed", 40), job("dead", 90))
        val recent = listOf(job("completed", 5), job("failed", 29))

        assertThat(retention.purgeOnce()).isEqualTo(3) // batch size 2: two rounds

        assertThat(old.map(::exists)).containsOnly(false)
        assertThat(recent.map(::exists)).containsOnly(true)
    }

    @Test
    fun `jobs still in flight are never deleted, however old`() {
        val inFlight = listOf(job("pending", createdMinutesAgo = 60 * 24 * 100), job("published", createdMinutesAgo = 60 * 24 * 100))
        // A dead job whose JobFailed has not been emitted yet (finished_at is null) must still reach its notifier.
        val unnotified = job("dead", createdMinutesAgo = 60 * 24 * 100)

        assertThat(retention.purgeOnce()).isZero()

        assertThat((inFlight + unnotified).map(::exists)).containsOnly(true)
    }

    @Test
    fun `dead letters older than their retention are trimmed and newer ones stay`() {
        val ops = redis.opsForStream<String, String>()
        val now = Instant.now().toEpochMilli()
        fun add(ageDays: Long) = ops.add(
            org.springframework.data.redis.connection.stream.StreamRecords.newRecord()
                .`in`(RESULTS_DLQ).withId(RecordId.of("${now - ageDays * 86_400_000}-0")).ofMap(mapOf("reason" to "x")),
        )
        add(30)
        add(20)
        add(12)
        add(10)
        add(8) // five old entries, batch size 2: three rounds
        val recent = add(2)

        retention.purgeOnce()

        assertThat(ops.range(RESULTS_DLQ, Range.unbounded()).orEmpty().map { it.id }).containsExactly(recent)
    }

    @Test
    fun `the queue is visible as metrics`() {
        job("pending", createdMinutesAgo = 90)
        job("pending", createdMinutesAgo = 5).also { jdbc.update("update core.job_outbox set publish_failures = 2 where id = ?", it) }
        job("published")
        job("dead")
        job("completed", 1)
        val registry = SimpleMeterRegistry().also { metrics.bindTo(it) }

        fun value(name: String, status: String? = null) =
            registry.get(name).let { if (status == null) it else it.tag("status", status) }.gauge().value()

        assertThat(value("alinha.jobs", "pending")).isEqualTo(2.0)
        assertThat(value("alinha.jobs", "published")).isEqualTo(1.0)
        assertThat(value("alinha.jobs", "dead")).isEqualTo(1.0)
        assertThat(value("alinha.jobs.publish.failing")).isEqualTo(1.0)
        assertThat(value("alinha.jobs.pending.oldest.age")).isBetween(89 * 60.0, 92 * 60.0)
    }

    @Test
    fun `an empty queue reads as zero, not as an error`() {
        val registry = SimpleMeterRegistry().also { metrics.bindTo(it) }

        assertThat(registry.get("alinha.jobs.pending.oldest.age").gauge().value()).isZero()
        assertThat(registry.get("alinha.jobs").tag("status", "pending").gauge().value()).isZero()
    }
}
