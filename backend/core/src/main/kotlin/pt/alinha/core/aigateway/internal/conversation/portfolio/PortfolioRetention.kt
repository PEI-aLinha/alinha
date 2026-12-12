package pt.alinha.core.aigateway.internal.conversation.portfolio

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionOperations
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Deletes the portfolio assistant's conversations with no activity for [retention] (180 days by default, ADR 0029; GDPR
 * storage limitation like ADR 0016). They belong to a person, not to a tenant, so one query covers every owner. The
 * messages go with each conversation (`on delete cascade`). The deletion is recorded in `core.portfolio_audit_event` by
 * actor `system`, with counts only: never an owner, a topic or a text.
 */
@Component
class PortfolioRetention(
    private val conversations: PortfolioConversationRepository,
    private val messages: PortfolioMessageRepository,
    private val audit: PortfolioAudit,
    private val tx: TransactionOperations,
    @Value("\${alinha.assistant.portfolio-retention:180d}") private val retention: Duration,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    init {
        require(!retention.isNegative && !retention.isZero) { "alinha.assistant.portfolio-retention must be positive" }
    }

    @Scheduled(cron = "\${alinha.assistant.portfolio-retention-cron:0 45 3 * * *}", zone = "Europe/Lisbon")
    fun run() {
        try {
            purge()
        } catch (error: RuntimeException) {
            // Only the type; the run is retried the next day.
            log.warn("Portfolio assistant retention failed ({}); retried on the next run", error.javaClass.simpleName)
        }
    }

    /** Deletes the expired conversations and their messages in one transaction with the audit entry; returns how many conversations. */
    fun purge(): Int = tx.execute {
        val cutoff = clock.instant().minus(retention)
        val messageCount = messages.countOfInactiveSince(cutoff)
        val count = conversations.deleteInactiveSince(cutoff)
        if (count > 0) {
            audit.record(
                PortfolioAudit.SYSTEM, PortfolioAudit.EXPIRED, UUID.nameUUIDFromBytes("portfolio-retention".toByteArray()),
                mapOf("conversations" to count, "messages" to messageCount, "olderThanDays" to retention.toDays()),
            )
        }
        count
    } ?: 0
}
