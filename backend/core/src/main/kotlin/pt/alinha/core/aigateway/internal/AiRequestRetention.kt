package pt.alinha.core.aigateway.internal

import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.Clock

/**
 * Deletes queued AI requests that finished more than `alinha.ai-service.retention` ago (RNF15, #318): their drafts are text
 * built from client data, and the drafting plugin already copied what it keeps. Open requests are never touched. The
 * provenance of every draft stays in the Audit Trail, which is append-only. Across tenants, like the retrier (core
 * only, JdbcClient), in batches so a long backlog does not hold a lock for long.
 */
@Component
class AiRequestRetention(
    private val jdbc: JdbcClient,
    private val properties: AiServiceProperties,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Once a day; also at start-up after a minute, so a deployment that restarts often still cleans up. */
    @Scheduled(initialDelayString = "PT1M", fixedDelayString = "\${alinha.ai-service.retention-check:PT24H}")
    fun purge() {
        val deleted = runCatching { purgeOnce() }
            .onFailure { log.error("Could not delete old AI requests, trying again at the next check", it) }
            .getOrDefault(0)
        if (deleted > 0) log.info("Deleted {} AI requests finished more than {} ago", deleted, properties.retention)
    }

    /** @return how many requests were deleted. */
    fun purgeOnce(): Int {
        val before = Timestamp.from(clock.instant().minus(properties.retention))
        var total = 0
        do {
            val deleted = jdbc.sql(
                """delete from core.ai_request where id in (
                       select id from core.ai_request
                       where status in ('completed', 'failed') and finished_at < ?
                       limit $BATCH)""",
            ).param(before).update()
            total += deleted
        } while (deleted == BATCH)
        return total
    }

    private companion object {
        const val BATCH = 500
    }
}
