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
class OutboxStatsTest {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) = JobsInfrastructure.register(registry)
    }

    @Autowired private lateinit var outbox: JobOutboxRepository
    @Autowired private lateinit var jdbc: JdbcTemplate

    @BeforeEach
    fun clean() {
        jdbc.execute("delete from core.job_outbox")
    }

    private fun job(status: String, set: String = "") {
        val id = checkNotNull(
            outbox.insert(NewOutboxJob(UUID.randomUUID(), UUID.randomUUID(), "evidence.collect", 1, "code-repository", "{}", 3, null)),
        )
        jdbc.update("update core.job_outbox set status = ?${if (set.isEmpty()) "" else ", $set"} where id = ?", status, id)
    }

    @Test
    fun `stats count pending, failing and dead jobs and the age of the oldest due one`() {
        job("pending", "next_attempt_at = now() - interval '5 minutes'")
        job("pending", "publish_failures = 2, next_attempt_at = now() + interval '1 hour'") // not due
        job("dead")
        job("published")

        val stats = outbox.stats()

        assertThat(stats.pending).isEqualTo(2)
        assertThat(stats.failing).isEqualTo(1)
        assertThat(stats.dead).isEqualTo(1)
        assertThat(stats.oldestDue.seconds).isBetween(290, 330)
    }

    @Test
    fun `nothing due means an age of zero`() {
        assertThat(outbox.stats().oldestDue.seconds).isZero()
    }
}
