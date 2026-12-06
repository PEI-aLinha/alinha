package pt.alinha.core.jobs.internal

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.boot.health.contributor.Status
import java.time.Duration

class JobsMonitoringTest {
    private val outbox = mock(JobOutboxRepository::class.java)
    private val stats = OutboxStatsCache(outbox)

    private fun stats(oldestDue: Duration) = OutboxStats(pending = 4, oldestDue = oldestDue, failing = 1, dead = 2)

    @Test
    fun `health is UP while due jobs are published promptly and DOWN after the maximum age`() {
        val health = JobsOutboxHealth(stats, JobsProperties(monitoring = JobsProperties.Monitoring(Duration.ofMinutes(10))))

        `when`(outbox.stats()).thenReturn(stats(Duration.ofMinutes(10)))
        assertThat(health.health().status).isEqualTo(Status.UP)
        assertThat(health.health().details).containsEntry("dead", 2L)

        val later = OutboxStatsCache(outbox, java.time.Clock.offset(java.time.Clock.systemUTC(), Duration.ofHours(1)))
        `when`(outbox.stats()).thenReturn(stats(Duration.ofMinutes(11)))
        assertThat(JobsOutboxHealth(later, JobsProperties()).health().status).isEqualTo(Status.DOWN)
    }

    @Test
    fun `health is UNKNOWN when the database cannot be read`() {
        `when`(outbox.stats()).thenThrow(org.springframework.dao.QueryTimeoutException("x"))

        assertThat(JobsOutboxHealth(stats, JobsProperties()).health().status).isEqualTo(Status.UNKNOWN)
    }

    @Test
    fun `gauges report the stats and share one query within the cache time`() {
        `when`(outbox.stats()).thenReturn(stats(Duration.ofSeconds(90)))
        val registry = SimpleMeterRegistry()
        JobsMetrics(registry, stats)

        assertThat(registry.get("alinha.jobs.outbox.pending").gauge().value()).isEqualTo(4.0)
        assertThat(registry.get("alinha.jobs.outbox.oldest_due_seconds").gauge().value()).isEqualTo(90.0)
        assertThat(registry.get("alinha.jobs.outbox.failing").gauge().value()).isEqualTo(1.0)
        assertThat(registry.get("alinha.jobs.outbox.dead").gauge().value()).isEqualTo(2.0)
        verify(outbox, times(1)).stats()
    }
}
