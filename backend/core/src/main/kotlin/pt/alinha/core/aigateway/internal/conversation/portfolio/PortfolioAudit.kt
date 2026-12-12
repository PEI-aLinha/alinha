package pt.alinha.core.aigateway.internal.conversation.portfolio

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

/**
 * The trail of the portfolio assistant's writes (RNF04): MANDATORY, so the entry commits or rolls back with the write.
 * Ids and flags only, never the text of a question or an answer (RNF14).
 */
@Component
class PortfolioAudit(private val events: PortfolioAuditRepository, private val clock: Clock = Clock.systemUTC()) {
    @Transactional(propagation = Propagation.MANDATORY)
    fun record(actor: String, action: String, entityId: UUID, details: Map<String, Any?> = emptyMap()) {
        events.save(PortfolioAuditEvent(UUID.randomUUID(), actor, action, entityId.toString(), details, clock.instant()))
    }

    companion object {
        const val CREATED = "portfolio-assistant.conversation-created"
        const val DELETED = "portfolio-assistant.conversation-deleted"
        const val EXPIRED = "portfolio-assistant.conversations-expired"
        const val SYSTEM = "system"
        /** `portfolio-assistant.action-executed`, `-dismissed` or `-failed`: what the consultant did with a proposed card (ADR 0030). */
        const val ACTION_PREFIX = "portfolio-assistant.action-"
        const val MESSAGE_SENT = "portfolio-assistant.message-sent"
    }
}
