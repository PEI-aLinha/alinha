package pt.alinha.core.aigateway.internal.conversation

import jakarta.persistence.AttributeConverter
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Converter
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import pt.alinha.core.tenant.TenantOwnedEntity
import java.time.Instant
import java.util.UUID

/** What a conversation is for. A policy draft is always held for the consultant (ADR 0016). */
enum class ConversationKind(val value: String) {
    QUESTION("question"), POLICY_DRAFT("policy_draft");

    companion object {
        fun of(value: String): ConversationKind = entries.first { it.value == value }
    }
}

enum class ConversationStatus(val value: String) {
    OPEN("open"), AWAITING_REVIEW("awaiting_review"), REVIEWED("reviewed");

    companion object {
        fun of(value: String): ConversationStatus = entries.first { it.value == value }
    }
}

enum class MessageRole(val value: String) {
    USER("user"), ASSISTANT("assistant"), CONSULTANT("consultant");

    companion object {
        fun of(value: String): MessageRole = entries.first { it.value == value }
    }
}

@Converter
class ConversationKindConverter : AttributeConverter<ConversationKind, String> {
    override fun convertToDatabaseColumn(attribute: ConversationKind?) = attribute?.value
    override fun convertToEntityAttribute(dbData: String?) = dbData?.let(ConversationKind::of)
}

@Converter
class ConversationStatusConverter : AttributeConverter<ConversationStatus, String> {
    override fun convertToDatabaseColumn(attribute: ConversationStatus?) = attribute?.value
    override fun convertToEntityAttribute(dbData: String?) = dbData?.let(ConversationStatus::of)
}

@Converter
class MessageRoleConverter : AttributeConverter<MessageRole, String> {
    override fun convertToDatabaseColumn(attribute: MessageRole?) = attribute?.value
    override fun convertToEntityAttribute(dbData: String?) = dbData?.let(MessageRole::of)
}

/** One person's conversation with the assistant in one organization (#350). [ownerSub] is their token `sub`. */
@Entity
@Table(schema = "core", name = "assistant_conversation")
class Conversation(
    @Id val id: UUID,
    @Column(name = "owner_sub", nullable = false, updatable = false) val ownerSub: String,
    @Convert(converter = ConversationKindConverter::class)
    @Column(nullable = false, updatable = false) val kind: ConversationKind,
    @Column(name = "created_at", nullable = false, updatable = false) val createdAt: Instant,
    topic: String? = null,
    status: ConversationStatus = ConversationStatus.OPEN,
    updatedAt: Instant = createdAt,
) : TenantOwnedEntity() {
    @Column var topic: String? = topic
        protected set

    @Convert(converter = ConversationStatusConverter::class)
    @Column(nullable = false) var status: ConversationStatus = status
        protected set

    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = updatedAt
        protected set

    @Column(name = "last_activity_at", nullable = false) var lastActivityAt: Instant = updatedAt
        protected set

    /** When a consultant last approved it; once set, reviewers see only the shared messages. */
    @Column(name = "reviewed_at") var reviewedAt: Instant? = null
        protected set

    fun rename(newTopic: String, now: Instant) {
        topic = newTopic
        touch(now)
    }

    /** Sets the topic from the first question when it has none yet. */
    fun nameAfter(question: String) {
        if (topic == null) topic = Topics.fromQuestion(question)
    }

    /** True when this moved the conversation to `awaiting_review` (it was not already waiting). */
    fun holdForReview(): Boolean {
        val moved = status != ConversationStatus.AWAITING_REVIEW
        status = ConversationStatus.AWAITING_REVIEW
        return moved
    }

    fun markReviewed(now: Instant) {
        status = ConversationStatus.REVIEWED
        reviewedAt = now
    }

    fun touch(now: Instant) {
        updatedAt = now
        lastActivityAt = now
    }
}

/** One message of a conversation. [heldForReview] replies are never shown to the client (ADR 0016). */
@Entity
@Table(schema = "core", name = "assistant_message")
class Message(
    @Id val id: UUID,
    @Column(name = "conversation_id", nullable = false, updatable = false) val conversationId: UUID,
    @Convert(converter = MessageRoleConverter::class)
    @Column(nullable = false, updatable = false) val role: MessageRole,
    @Column(name = "author_sub", updatable = false) val authorSub: String?,
    text: String,
    @Column(nullable = false, updatable = false) val sources: Array<String> = emptyArray(),
    notAnswered: Boolean = false,
    heldForReview: Boolean = false,
    @Column(name = "created_at", nullable = false, updatable = false) val createdAt: Instant,
    shared: Boolean = false,
) : TenantOwnedEntity() {
    /**
     * Seen by reviewers: part of an exchange held for review, or there when a review happened. After the first review
     * reviewers see only these, so the person's ordinary exchanges since then stay private (ADR 0016). Never unset.
     */
    @Column(nullable = false) var shared: Boolean = shared
        protected set

    fun share() {
        shared = true
    }

    @Column(nullable = false) var text: String = text
        protected set

    /** The platform's "not covered" reply; a consultant's edit makes it an answer. */
    @Column(name = "not_answered", nullable = false) var notAnswered: Boolean = notAnswered
        protected set

    /** The AI's text before a consultant's edit; null when not edited. */
    @Column(name = "original_text") var originalText: String? = null
        protected set

    @Column(name = "held_for_review", nullable = false) var heldForReview: Boolean = heldForReview
        protected set

    /**
     * Approves the reply, with the consultant's [edited] text instead of the AI's when given. An edited "not answered"
     * reply is the consultant's answer, so it no longer offers to ask the consultant.
     */
    fun release(edited: String?) {
        if (edited != null && edited != text) {
            if (originalText == null) originalText = text
            text = edited
            notAnswered = false
        }
        heldForReview = false
    }
}

/** Topics as the prototype makes them: the start of the first question. */
object Topics {
    const val MAX_TOPIC = 40
    private const val FROM_QUESTION = 34

    fun fromQuestion(question: String): String {
        val trimmed = question.trim()
        if (trimmed.length <= FROM_QUESTION) return trimmed
        return trimmed.take(FROM_QUESTION).trimEnd() + "…"
    }
}
