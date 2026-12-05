package pt.alinha.core.jobs.internal

import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock

/** Deletes ended jobs older than `alinha.jobs.retention.keep` (#87): core.job_outbox would otherwise grow forever. */
@Component
class OutboxRetention(
    private val outbox: JobOutboxRepository,
    private val properties: JobsProperties,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(
        initialDelayString = "\${alinha.jobs.retention.interval-ms:3600000}",
        fixedDelayString = "\${alinha.jobs.retention.interval-ms:3600000}",
    )
    fun poll() {
        if (properties.retention.enabled) purge()
    }

    /** @return rows deleted. Keeps going in batches until one is not full; a failure waits for the next round. */
    fun purge(): Int {
        val cutoff = clock.instant().minus(properties.retention.keep)
        var total = 0
        try {
            do {
                val deleted = outbox.deleteFinishedBefore(cutoff, properties.retention.batchSize)
                total += deleted
            } while (deleted == properties.retention.batchSize)
        } catch (e: RuntimeException) {
            log.error("Job outbox retention failed after deleting {} row(s), retrying next round", total, e)
        }
        if (total > 0) log.info("Deleted {} finished job(s) from the outbox, finished before {}", total, cutoff)
        return total
    }
}
