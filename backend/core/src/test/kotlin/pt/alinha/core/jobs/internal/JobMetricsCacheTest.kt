package pt.alinha.core.jobs.internal

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.boot.health.contributor.Status
import org.springframework.dao.QueryTimeoutException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** #87: the one cached read behind the job gauges and the `jobsOutbox` health check. */
class JobMetricsCacheTest {
    private class MutableClock(var now: Instant = Instant.parse("2026-12-06T12:00:00Z")) : Clock() {
        override fun instant() = now
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId) = this
        fun advance(by: Duration) {
            now = now.plus(by)
        }
    }

    private val ttl = Duration.ofSeconds(5)
    private val clock = MutableClock()
    private val outbox = mock(JobOutboxRepository::class.java)
    private val metrics = JobMetrics(outbox, clock, ttl)

    private fun stats(pending: Long = 4, oldestAge: Duration = Duration.ZERO) =
        QueueStats(pending = pending, published = 1, dead = 2, publishFailing = 1, oldestPendingAgeSeconds = oldestAge.seconds.toDouble())

    private fun health(maxPendingAge: Duration = Duration.ofMinutes(10)) =
        JobsOutboxHealth(metrics, JobsProperties(monitoring = JobsProperties.Monitoring(maxPendingAge)))

    @Test
    fun `one query within the TTL, a second one after it`() {
        `when`(outbox.queueStats()).thenReturn(stats(pending = 4), stats(pending = 7))

        assertThat(metrics.stats().pending).isEqualTo(4)
        clock.advance(ttl.minusMillis(1))
        assertThat(metrics.stats().pending).isEqualTo(4)
        verify(outbox, times(1)).queueStats()

        clock.advance(Duration.ofMillis(1))
        assertThat(metrics.stats().pending).isEqualTo(7)
        verify(outbox, times(2)).queueStats()
    }

    @Test
    fun `a failed read is not retried within the TTL and leaves no stale value`() {
        `when`(outbox.queueStats())
            .thenReturn(stats(pending = 4))
            .thenThrow(QueryTimeoutException("db down"))
            .thenReturn(stats(pending = 9))
        assertThat(metrics.stats().pending).isEqualTo(4)

        clock.advance(ttl)
        assertThatThrownBy { metrics.stats() }.isInstanceOf(QueryTimeoutException::class.java)
        assertThatThrownBy { metrics.stats() }.isInstanceOf(QueryTimeoutException::class.java)
        verify(outbox, times(2)).queueStats()

        clock.advance(ttl)
        assertThat(metrics.stats().pending).isEqualTo(9)
        verify(outbox, times(3)).queueStats()
    }

    @Test
    fun `invalidate forces the next read`() {
        `when`(outbox.queueStats()).thenReturn(stats(pending = 4), stats(pending = 5))
        metrics.stats()

        metrics.invalidate()

        assertThat(metrics.stats().pending).isEqualTo(5)
    }

    @Test
    fun `health is UP up to the maximum age and DOWN past it`() {
        `when`(outbox.queueStats()).thenReturn(stats(oldestAge = Duration.ofMinutes(10)), stats(oldestAge = Duration.ofMinutes(11)))

        assertThat(health().health().status).isEqualTo(Status.UP)
        assertThat(health().health().details).containsEntry("dead", 2L)
        clock.advance(ttl)
        assertThat(health().health().status).isEqualTo(Status.DOWN)
    }

    @Test
    fun `health is UNKNOWN when the database cannot be read`() {
        `when`(outbox.queueStats()).thenThrow(QueryTimeoutException("db down"))

        assertThat(health().health().status).isEqualTo(Status.UNKNOWN)
    }
}
