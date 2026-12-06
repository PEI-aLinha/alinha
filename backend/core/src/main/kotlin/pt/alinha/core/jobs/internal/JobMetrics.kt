package pt.alinha.core.jobs.internal

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.binder.MeterBinder
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * The job queue as Micrometer gauges (alinha#87), bound by Spring Boot when a registry exists:
 * `alinha.jobs{status=pending|published|dead}`, `alinha.jobs.publish.failing` (pending jobs Redis keeps refusing) and
 * `alinha.jobs.pending.oldest.age` (seconds). Alert on the last one: a pending job that old means the relay cannot
 * reach Redis. The `jobsOutbox` health check reads the same [stats].
 *
 * One query serves every gauge and the health check for [ttl], so a scrape is a single round trip. A failed read is
 * kept for [ttl] too: callers get the same error without querying a database that is already struggling, and never a
 * stale value. There is no lock: at worst two callers that find the read expired at the same moment both query.
 */
@Component
class JobMetrics(
    private val outbox: JobOutboxRepository,
    private val clock: Clock = Clock.systemUTC(),
    private val ttl: Duration = DEFAULT_TTL,
) : MeterBinder {
    private class Read(val at: Instant, val stats: Result<QueueStats>)

    @Volatile private var last: Read? = null

    /** Forgets the cached read, so the next gauge value comes from the database. */
    internal fun invalidate() {
        last = null
    }

    /** The queue as last read, at most [ttl] ago. Throws what the read threw, for [ttl] after it failed. */
    fun stats(): QueueStats {
        val now = clock.instant()
        val read = last?.takeIf { now.isBefore(it.at.plus(ttl)) } ?: Read(now, read()).also { last = it }
        return read.stats.getOrThrow()
    }

    private fun read(): Result<QueueStats> =
        try {
            Result.success(outbox.queueStats())
        } catch (e: RuntimeException) {
            Result.failure(e)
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

    companion object {
        val DEFAULT_TTL: Duration = Duration.ofSeconds(5)
    }
}
