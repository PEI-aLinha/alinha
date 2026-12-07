package pt.alinha.core.jobs.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.health.contributor.Status
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.util.UUID

/** #87: `jobsOutbox` against real rows, in the states the relay leaves them in while Redis is down. */
@SpringBootTest(
    classes = [JobsTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = ["alinha.jobs.monitoring.max-pending-age=10m"],
)
class JobsOutboxHealthTest {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) = JobsInfrastructure.register(registry)
    }

    @Autowired private lateinit var outbox: JobOutboxRepository
    @Autowired private lateinit var metrics: JobMetrics
    @Autowired private lateinit var health: JobsOutboxHealth
    @Autowired private lateinit var jdbc: JdbcTemplate

    @BeforeEach
    fun clean() {
        jdbc.execute("delete from core.job_outbox")
        metrics.invalidate()
    }

    private fun pendingJob(createdMinutesAgo: Int): UUID =
        checkNotNull(
            outbox.insert(NewOutboxJob(UUID.randomUUID(), UUID.randomUUID(), "evidence.collect", 1, "code-repository", "{}", 3, null)),
        ).also { jdbc.update("update core.job_outbox set created_at = now() - ? * interval '1 minute' where id = ?", createdMinutesAgo, it) }

    @Test
    fun `DOWN when Redis has refused old jobs for longer than the maximum, though the relay keeps them due`() {
        // What the relay does while Redis is down: every failed round pushes next_attempt_at forward.
        pendingJob(createdMinutesAgo = 30).also { outbox.deferPublish(it, "redis down", retryInMillis = 1_000) }
        pendingJob(createdMinutesAgo = 20).also { outbox.markPublishFailed(it, "redis down", retryInMillis = 60_000, dead = false) }

        val result = health.health()

        assertThat(result.status).isEqualTo(Status.DOWN)
        assertThat(result.details).containsEntry("pending", 2L).containsEntry("publishFailing", 1L)
        assertThat(result.details["oldestPendingSeconds"] as Long).isBetween(29 * 60L, 31 * 60L)
    }

    @Test
    fun `UP while pending jobs are younger than the maximum`() {
        pendingJob(createdMinutesAgo = 2).also { outbox.deferPublish(it, "redis down", retryInMillis = 1_000) }

        assertThat(health.health().status).isEqualTo(Status.UP)
    }

    @Test
    fun `UP with an empty queue`() {
        assertThat(health.health().status).isEqualTo(Status.UP)
    }
}
