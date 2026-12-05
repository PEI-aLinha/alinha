package pt.alinha.core.jobs.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.util.UUID

@SpringBootTest(classes = [JobsTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
class OutboxRetentionTest {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) = JobsInfrastructure.register(registry)
    }

    @Autowired private lateinit var retention: OutboxRetention
    @Autowired private lateinit var outbox: JobOutboxRepository
    @Autowired private lateinit var jdbc: JdbcTemplate

    @BeforeEach
    fun clean() {
        jdbc.execute("delete from core.job_outbox")
    }

    private fun job(status: String, finishedDaysAgo: Int?): UUID {
        val id = checkNotNull(
            outbox.insert(NewOutboxJob(UUID.randomUUID(), UUID.randomUUID(), "evidence.collect", 1, "code-repository", "{}", 3, null)),
        )
        jdbc.update(
            "update core.job_outbox set status = ?, finished_at = now() - make_interval(days => ?) where id = ?",
            status, finishedDaysAgo, id,
        )
        if (finishedDaysAgo == null) jdbc.update("update core.job_outbox set finished_at = null where id = ?", id)
        return id
    }

    private fun ids() = jdbc.queryForList("select id from core.job_outbox", UUID::class.java).toSet()

    @Test
    fun `deletes ended jobs older than the retention period and keeps everything else`() {
        val oldCompleted = job("completed", 31)
        val oldFailed = job("failed", 45)
        val oldDead = job("dead", 40)
        val recent = job("completed", 29)
        val deadUnannounced = job("dead", null) // no finish date yet: its JobFailed was not emitted
        val pending = job("pending", null)
        val published = job("published", null)

        val deleted = retention.purge()

        assertThat(deleted).isEqualTo(3)
        assertThat(ids()).containsExactlyInAnyOrder(recent, deadUnannounced, pending, published)
        assertThat(setOf(oldCompleted, oldFailed, oldDead)).doesNotContainAnyElementsOf(ids())
    }

    @Test
    fun `purges in batches until none is left`() {
        repeat(5) { job("completed", 60) }
        val small = OutboxRetention(outbox, JobsProperties(retention = JobsProperties.Retention(batchSize = 2)))

        assertThat(small.purge()).isEqualTo(5)
        assertThat(ids()).isEmpty()
    }

    @Test
    fun `stats count pending, failing and dead jobs and the age of the oldest due one`() {
        val due = job("pending", null)
        jdbc.update("update core.job_outbox set next_attempt_at = now() - interval '5 minutes' where id = ?", due)
        val failing = job("pending", null)
        jdbc.update("update core.job_outbox set publish_failures = 2, next_attempt_at = now() + interval '1 hour' where id = ?", failing)
        job("dead", 1)

        val stats = outbox.stats()

        assertThat(stats.pending).isEqualTo(2)
        assertThat(stats.failing).isEqualTo(1)
        assertThat(stats.dead).isEqualTo(1)
        assertThat(stats.oldestDue.seconds).isBetween(290, 330) // the one in the future is not due
    }
}
