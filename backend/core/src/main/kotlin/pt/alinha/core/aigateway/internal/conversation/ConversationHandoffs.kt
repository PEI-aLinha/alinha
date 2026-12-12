package pt.alinha.core.aigateway.internal.conversation

import org.springframework.context.ApplicationEventPublisher
import pt.alinha.core.aigateway.ConversationHandedBack
import pt.alinha.core.aigateway.ConversationHandedOff
import pt.alinha.core.aigateway.HandoffReason
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.tenant.CorrelationContext
import pt.alinha.core.tenant.TenantContext
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** The database keeps microseconds: the clock is read at that precision, so [tick] always yields a distinct, later stored instant. */
internal fun Clock.now(): Instant = instant().truncatedTo(ChronoUnit.MICROS)

/** [steps] microseconds later: messages written in one request keep the order they were written in. */
internal fun Instant.tick(steps: Long = 1): Instant = plus(steps, ChronoUnit.MICROS)

/**
 * The handoff to a consultant and the handback (ADR 0018, 0025), split from [Conversations]: the state change, the
 * notice in the thread, the audit record and the event, always inside the caller's transaction. Audited with ids and
 * flags only, never a message's text.
 */
internal class ConversationHandoffs(
    private val messages: MessageRepository,
    private val audit: AuditTrail,
    private val tenants: TenantContext,
    private val correlation: CorrelationContext,
    private val events: ApplicationEventPublisher,
) {
    /**
     * Hands [conversation] off: everything said so far becomes visible to the consultant, the person is told in the
     * thread, and the event goes out after the state change. Does nothing more when a consultant is already in it, so
     * a second notice or event is never written. [auto]: the core decided it from the AI Service's deterministic
     * signal, the person did not ask (ADR 0025); the notice then says so.
     */
    fun handOff(
        conversation: Conversation, now: Instant, withNote: Boolean,
        reason: HandoffReason = HandoffReason.REQUESTED, auto: Boolean = false,
    ) {
        messages.findByConversationIdOrderByCreatedAtAscIdAsc(conversation.id).forEach { it.share() }
        if (!conversation.handOff(reason, now)) return
        messages.save(notice(conversation.id, if (auto) AUTO_NOTICE else REQUESTED_NOTICE, now))
        conversation.touch(now)
        val details = linkedMapOf<String, Any?>("reason" to reason.wireName, "withNote" to withNote)
        if (auto) details["auto"] = true
        audit.record(Conversations.HANDED_OFF, Conversations.ENTITY, conversation.id.toString(), details)
        events.publishEvent(ConversationHandedOff(tenants.current(), correlation.current(), now, conversation.id, conversation.ownerSub, reason))
    }

    /** The consultant is done; a reply still held for review keeps the conversation `awaiting_review`. */
    fun handBack(conversation: Conversation, now: Instant) {
        val all = messages.findByConversationIdOrderByCreatedAtAscIdAsc(conversation.id)
        val held = all.any { it.heldForReview }
        // Everything the consultant saw stays theirs to see; what the person asks from now on is private again.
        all.forEach { it.share() }
        conversation.handBack(now, held)
        messages.save(notice(conversation.id, HANDBACK_NOTICE, now))
        conversation.touch(now)
        audit.record(Conversations.HANDED_BACK, Conversations.ENTITY, conversation.id.toString(), mapOf("heldReplies" to held))
        events.publishEvent(ConversationHandedBack(tenants.current(), correlation.current(), now, conversation.id, conversation.ownerSub))
    }

    private fun notice(conversationId: UUID, text: String, now: Instant) =
        Message(UUID.randomUUID(), conversationId, MessageRole.NOTICE, null, text, createdAt = now, shared = true)

    companion object {
        /** The person asked for a consultant. */
        const val REQUESTED_NOTICE =
            "Passámos a conversa à equipa de consultoria. Um consultor vai responder aqui assim que possível; até lá, o assistente não responde."
        /** The core handed off because the assistant could not answer reliably. */
        const val AUTO_NOTICE =
            "Não consegui responder a isto com segurança. Passámos a conversa à equipa de consultoria; um consultor responde aqui assim que possível."
        const val HANDBACK_NOTICE = "A equipa de consultoria devolveu a conversa ao assistente. Pode continuar a perguntar."
    }
}
