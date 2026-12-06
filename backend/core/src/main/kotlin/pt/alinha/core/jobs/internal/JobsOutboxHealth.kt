package pt.alinha.core.jobs.internal

import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * `jobsOutbox` in `/actuator/health` (#87): DOWN when the oldest pending job was created longer than
 * `alinha.jobs.monitoring.max-pending-age` ago, i.e. Redis has been refusing it for that long. Measured from
 * `created_at`, not `next_attempt_at`: every failed publish pushes `next_attempt_at` forward, so a job that is due
 * always looks fresh. Reads [JobMetrics.stats], the same cached read as the gauges.
 *
 * Left out of the `runtime` health group the container healthcheck reads: restarting the application does not bring
 * Redis back, it only restart-loops the container.
 */
@Component("jobsOutbox")
class JobsOutboxHealth(private val metrics: JobMetrics, private val properties: JobsProperties) : HealthIndicator {
    override fun health(): Health {
        val stats = try {
            metrics.stats()
        } catch (e: RuntimeException) {
            return Health.unknown().withDetail("error", e.javaClass.simpleName).build()
        }
        val oldest = Duration.ofMillis((stats.oldestPendingAgeSeconds * MILLIS_PER_SECOND).toLong())
        val builder = if (oldest > properties.monitoring.maxPendingAge) Health.down() else Health.up()
        return builder
            .withDetail("pending", stats.pending)
            .withDetail("oldestPendingSeconds", oldest.seconds)
            .withDetail("publishFailing", stats.publishFailing)
            .withDetail("dead", stats.dead)
            .build()
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1000
    }
}
