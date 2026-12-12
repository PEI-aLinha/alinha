package pt.alinha.core.aigateway.internal.conversation

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.Repository
import org.springframework.data.repository.query.Param
import java.time.Instant
import java.util.UUID

/**
 * The tenant filter (TenantOwnedEntity) keeps every query inside the current organization; who may see a
 * conversation inside it is decided by the service. The bulk delete names the tenant itself, so it never relies on
 * Hibernate adding its tenant restriction to a JPQL `delete`.
 */
interface ConversationRepository : Repository<Conversation, UUID> {
    fun save(conversation: Conversation): Conversation

    fun findById(id: UUID): Conversation?

    /**
     * The conversation with its row locked until the transaction ends: storing a reply and a review never interleave,
     * so a review never approves a reply it did not see, and two reviews of one conversation run one after the other.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    fun findLockedById(id: UUID): Conversation?

    fun delete(conversation: Conversation)

    fun findByOwnerSubOrderByUpdatedAtDesc(ownerSub: String): List<Conversation>

    /** The consultant's inbox for the current organization (ADR 0018): the ones a consultant is called to, oldest first. */
    fun findByStatusAndHandoffActiveTrueOrderByHandoffAtAscIdAsc(status: ConversationStatus): List<Conversation>

    /** The most recent conversation of the current organization in [status] still waiting for the consultant. */
    fun findFirstByStatusAndHandoffActiveTrueOrderByHandoffAtDescIdDesc(status: ConversationStatus): Conversation?

    /** The conversations of the current organization in [status]: counted by the consultant's briefing, never read. */
    fun findByStatus(status: ConversationStatus): List<Conversation>

    /** The caller's own, and everyone's that were sent to the consultant. */
    fun findByOwnerSubOrStatusInOrderByUpdatedAtDesc(ownerSub: String, statuses: Collection<ConversationStatus>): List<Conversation>

    /** The messages go with them (`on delete cascade`). */
    @Modifying
    @Query("delete from Conversation c where c.tenantId = :tenant and c.lastActivityAt < :before")
    fun deleteInactiveSince(@Param("tenant") tenant: UUID, @Param("before") before: Instant): Int
}

/** One group of the feedback summary: how many replies got [rating] for [reason] (null: none given). */
interface FeedbackCount {
    val rating: String
    val reason: String?
    val total: Long
}

interface MessageRepository : Repository<Message, UUID> {
    fun save(message: Message): Message

    fun findById(id: UUID): Message?

    /** Ratings of the current organization's replies, grouped: counts only, never a message. */
    @Query(
        "select m.feedbackRating as rating, m.feedbackReason as reason, count(m) as total from Message m " +
            "where m.feedbackRating is not null group by m.feedbackRating, m.feedbackReason",
    )
    fun feedbackCounts(): List<FeedbackCount>

    fun findByConversationIdOrderByCreatedAtAscIdAsc(conversationId: UUID): List<Message>

    fun findByConversationIdInOrderByCreatedAtAscIdAsc(conversationIds: Collection<UUID>): List<Message>

}
