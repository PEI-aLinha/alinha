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
