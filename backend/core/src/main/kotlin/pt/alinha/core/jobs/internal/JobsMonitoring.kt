package pt.alinha.core.jobs.internal

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** Reads [JobOutboxRepository.stats] at most once per [ttl], however many meters and health checks ask. */
@Component
class OutboxStatsCache(private val outbox: JobOutboxRepository, private val clock: Clock = Clock.systemUTC()) {
    private val ttl = Duration.ofSeconds(10)
    private var at: Instant = Instant.MIN
    private var last: OutboxStats? = null

    @Synchronized
    fun get(): OutboxStats {
        val now = clock.instant()
        val cached = last
        if (cached != null && now < at.plus(ttl)) return cached
        return outbox.stats().also { last = it; at = now }
    }
}

/**
 * Micrometer gauges on core.job_outbox (#87): `alinha.jobs.outbox.pending`, `.oldest_due_seconds` (a job that is due
 * but not yet published; grows while Redis is down), `.failing` (pending after a failed publish) and `.dead`.
 */
@Component
class JobsMetrics(registry: MeterRegistry, stats: OutboxStatsCache) {
    init {
        gauge(registry, "pending", "Jobs waiting to be published") { stats.get().pending.toDouble() }
        gauge(registry, "oldest_due_seconds", "Age of the oldest due job still unpublished") {
            stats.get().oldestDue.seconds.toDouble()
        }
        gauge(registry, "failing", "Pending jobs whose last publish failed") { stats.get().failing.toDouble() }
        gauge(registry, "dead", "Jobs that gave up publishing") { stats.get().dead.toDouble() }
    }

    private fun gauge(registry: MeterRegistry, name: String, description: String, value: () -> Double) {
        Gauge.builder("alinha.jobs.outbox.$name", value).description(description).register(registry)
    }
}

/**
 * `jobsOutbox` in `/actuator/health`: DOWN when a due job has waited longer than `alinha.jobs.monitoring.max-pending-age`
 * (Redis down for too long). Left out of the `runtime` health group: restarting the application does not bring Redis
 * back.
 */
@Component("jobsOutbox")
class JobsOutboxHealth(private val stats: OutboxStatsCache, private val properties: JobsProperties) : HealthIndicator {
    override fun health(): Health {
        val s = try {
            stats.get()
        } catch (e: RuntimeException) {
            return Health.unknown().withDetail("error", e.javaClass.simpleName).build()
        }
        val builder = if (s.oldestDue > properties.monitoring.maxPendingAge) Health.down() else Health.up()
        return builder
            .withDetail("pending", s.pending)
            .withDetail("oldestDueSeconds", s.oldestDue.seconds)
            .withDetail("dead", s.dead)
            .build()
    }
}
