package pt.alinha.core.jobs.internal

import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * Keeps `core.job_outbox` and the results dead-letter stream from growing forever (alinha#87). Finished jobs older than
 * `retention.finished-after` are deleted in batches (the audit trail keeps their history; `JobResults.find` then answers
 * null); dead letters older than `retention.dead-letters-after` are removed from `alinha:jobs:results:dead`.
 * A job in flight, or a `dead` one whose JobFailed has not been emitted, is never deleted.
 */
@Component
class JobRetention(
    private val outbox: JobOutboxRepository,
    private val streams: RedisJobStreams,
    private val properties: JobsProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${alinha.jobs.retention.poll-interval-ms:3600000}")
    fun poll() {
        if (properties.retention.enabled) purgeOnce()
    }

    /** @return outbox rows deleted. A Redis failure only skips the dead letters until the next round. */
    fun purgeOnce(): Int {
        val settings = properties.retention
        var deleted = 0
        do {
            val batch = outbox.deleteFinishedBefore(settings.finishedAfter.toMillis(), settings.batchSize)
            deleted += batch
        } while (batch == settings.batchSize)
        if (deleted > 0) log.info("Job retention deleted {} finished job(s) older than {}", deleted, settings.finishedAfter)
        try {
            val trimmed = streams.trimDeadLetters(Instant.now().minus(settings.deadLettersAfter), settings.batchSize)
            if (trimmed > 0) log.info("Job retention removed {} dead letter(s) older than {}", trimmed, settings.deadLettersAfter)
        } catch (e: DataAccessException) {
            log.warn("Could not trim the results dead-letter stream, retrying next round: {}", e.message)
        }
        return deleted
    }
}
