package pt.alinha.core.jobs.internal

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.binder.MeterBinder
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * The job queue as Micrometer gauges (alinha#87), bound by Spring Boot when a registry exists:
 * `alinha.jobs{status=pending|published|dead}`, `alinha.jobs.publish.failing` (pending jobs Redis keeps refusing) and
 * `alinha.jobs.pending.oldest.age` (seconds). Alert on the last one: a pending job that old means the relay cannot
 * reach Redis. One query serves every gauge for [CACHE], so a scrape is a single round trip.
 */
@Component
class JobMetrics(private val outbox: JobOutboxRepository) : MeterBinder {
    @Volatile private var cached: QueueStats? = null
    @Volatile private var readAt = 0L

    /** Forgets the cached read, so the next gauge value comes from the database. */
    internal fun invalidate() {
        cached = null
    }

    private fun stats(): QueueStats {
        val now = System.nanoTime()
        cached?.takeIf { now - readAt < CACHE.toNanos() }?.let { return it }
        return outbox.queueStats().also {
            cached = it
            readAt = now
        }
    }

    override fun bindTo(registry: MeterRegistry) {
        listOf<Pair<String, (QueueStats) -> Long>>(
            "pending" to { it.pending }, "published" to { it.published }, "dead" to { it.dead },
        ).forEach { (status, value) ->
            Gauge.builder("alinha.jobs") { value(stats()).toDouble() }
                .tag("status", status).description("Jobs in core.job_outbox by status").register(registry)
        }
        Gauge.builder("alinha.jobs.publish.failing") { stats().publishFailing.toDouble() }
            .description("Pending jobs whose publish to Redis has failed").register(registry)
        Gauge.builder("alinha.jobs.pending.oldest.age") { stats().oldestPendingAgeSeconds }
            .baseUnit("seconds").description("Age of the oldest pending job").register(registry)
    }

    private companion object {
        val CACHE: Duration = Duration.ofSeconds(5)
    }
}
