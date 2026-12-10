package pt.alinha.core.aigateway

import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import java.time.Instant
import java.util.UUID

/**
 * A conversation now waits for the organization's consultant (#350, ADR 0016): the assistant drafted something (a
 * policy, an incident notification, a report) that the client sees only after a consultant approves it. Published
 * only on the transition to `awaiting_review`. Ids only: [ownerSub] is the token `sub` of who started it.
 */
data class ConversationSubmittedForReview(
    override val tenantId: TenantId,
    override val correlationId: UUID,
    override val occurredAt: Instant,
    val conversationId: UUID,
    val ownerSub: String,
) : DomainEvent

/** A consultant approved (and possibly edited) the held replies of a conversation: its owner can now read them. */
data class ConversationReviewed(
    override val tenantId: TenantId,
    override val correlationId: UUID,
    override val occurredAt: Instant,
    val conversationId: UUID,
    val ownerSub: String,
) : DomainEvent

/**
 * A conversation now waits for a consultant in the thread (ADR 0018): the person asked, or the assistant was not reliable
 * enough ([reason]). Published only on the transition to `handed_off`, after the state change. Ids and the reason only:
 * never a message. The assistant does not answer until [ConversationHandedBack].
 */
data class ConversationHandedOff(
    override val tenantId: TenantId,
    override val correlationId: UUID,
    override val occurredAt: Instant,
    val conversationId: UUID,
    val ownerSub: String,
    val reason: HandoffReason,
) : DomainEvent

/** A consultant gave the conversation back to the assistant (ADR 0018): it answers again. */
data class ConversationHandedBack(
    override val tenantId: TenantId,
    override val correlationId: UUID,
    override val occurredAt: Instant,
    val conversationId: UUID,
    val ownerSub: String,
) : DomainEvent

/** A consultant wrote in a handed-off conversation (ADR 0018): its owner has a new message. No text in the event. */
data class ConversationConsultantReplied(
    override val tenantId: TenantId,
    override val correlationId: UUID,
    override val occurredAt: Instant,
    val conversationId: UUID,
    val ownerSub: String,
) : DomainEvent
