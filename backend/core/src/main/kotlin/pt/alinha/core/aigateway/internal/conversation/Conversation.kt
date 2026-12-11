package pt.alinha.core.aigateway.internal.conversation

import jakarta.persistence.AttributeConverter
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Converter
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.ColumnTransformer
import pt.alinha.core.aigateway.AnswerKind
import pt.alinha.core.aigateway.HandoffReason
import pt.alinha.core.aigateway.AssistantActionKind
import pt.alinha.core.aigateway.ProposedAction
import pt.alinha.core.aigateway.ProposedActionState
import pt.alinha.core.aigateway.ProposedContinuation
import pt.alinha.core.aigateway.internal.changesARecord
import pt.alinha.core.aigateway.internal.subject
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
    OPEN("open"), AWAITING_REVIEW("awaiting_review"), REVIEWED("reviewed"),

    /** A consultant is in the thread (ADR 0018): the assistant does not answer while [Conversation.handoffActive]. */
    HANDED_OFF("handed_off");

    companion object {
        fun of(value: String): ConversationStatus = entries.first { it.value == value }
    }
}

enum class MessageRole(val value: String) {
    USER("user"), ASSISTANT("assistant"), CONSULTANT("consultant"),

    /** The platform's own line in the thread (a hand off, a hand back): never sent to the AI. */
    NOTICE("notice");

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
class HandoffReasonConverter : AttributeConverter<HandoffReason, String> {
    override fun convertToDatabaseColumn(attribute: HandoffReason?) = attribute?.wireName
    override fun convertToEntityAttribute(dbData: String?) = HandoffReason.of(dbData)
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

    /** Why a consultant was called, kept after a hand back (ADR 0018). */
    @Convert(converter = HandoffReasonConverter::class)
    @Column(name = "handoff_reason") var handoffReason: HandoffReason? = null
        protected set

    @Column(name = "handoff_at") var handoffAt: Instant? = null
        protected set

    /** True while the assistant is paused because a consultant is in the thread. */
    @Column(name = "handoff_active", nullable = false) var handoffActive: Boolean = false
        protected set

    /** True when this moved the conversation to `handed_off` (it was not already there, active). */
    fun handOff(reason: HandoffReason, now: Instant): Boolean {
        val moved = !(status == ConversationStatus.HANDED_OFF && handoffActive)
        status = ConversationStatus.HANDED_OFF
        if (moved) {
            handoffReason = reason
            handoffAt = now
            handoffActive = true
        }
        return moved
    }

    /** The consultant is done. [heldReplies]: replies still waiting for approval keep the conversation reviewable. */
    fun handBack(now: Instant, heldReplies: Boolean) {
        handoffActive = false
        reviewedAt = now
        status = if (heldReplies) ConversationStatus.AWAITING_REVIEW else ConversationStatus.REVIEWED
    }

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
        // A consultant is already in the thread: the held reply waits for them, there is nobody else to alert.
        if (status == ConversationStatus.HANDED_OFF) return false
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
    /** What an assistant reply is (RF21 as amended); null for other roles and for "not answered". */
    @Column(name = "answer_kind", updatable = false) val answerKind: String? = null,
    /** The assistant suggests asking the consultant: the person sees a one-click card (ADR 0018). */
    @Column(name = "handoff_suggested", nullable = false, updatable = false) val handoffSuggested: Boolean = false,
    actions: List<ProposedAction> = emptyList(),
) : TenantOwnedEntity() {
    /**
     * The operations proposed with this reply, as the core validated them, with their state: JSON in a `jsonb` column
     * (written with a cast: the column is not a JDBC `varchar`).
     */
    @Column(name = "actions", nullable = false, columnDefinition = "jsonb")
    @ColumnTransformer(read = "actions::text", write = "cast(? as jsonb)")
    var actionsJson: String = StoredActions.write(actions)
        protected set

    val actions: List<ProposedAction> get() = StoredActions.read(actionsJson)

    /** Records what the person did with a proposed action. False when this message does not hold it or it is final. */
    fun settle(
        actionId: java.util.UUID,
        state: ProposedActionState,
        amend: (ProposedAction) -> ProposedAction = { it },
    ): Settled {
        val all = actions
        val found = all.firstOrNull { it.id == actionId } ?: return Settled.NOT_HERE
        // A card replaced while the person was confirming it: the write happened, so it is still recorded.
        val lateWrite = found.state == ProposedActionState.SUPERSEDED && state == ProposedActionState.EXECUTED
        if (found.state != ProposedActionState.PENDING && !lateWrite) return Settled.FINAL
        actionsJson = StoredActions.write(all.map { if (it.id == actionId) amend(it).copy(state = state) else it })
        return Settled.DONE
    }

    /** The card [actionId] of this reply, or null. */
    fun card(actionId: java.util.UUID): ProposedAction? = actions.firstOrNull { it.id == actionId }

    /** Records that the assistant has gone on after the card [actionId]: it never does again. */
    fun markContinued(actionId: java.util.UUID) {
        val all = actions
        actionsJson = StoredActions.write(
            all.map { if (it.id == actionId) it.copy(continuation = ProposedContinuation.DONE, continuationClaimedAt = null) else it },
        )
    }

    /** Moves the continuation of card [actionId] to [to]; [claimedAt] is the lease start of an in-progress claim. */
    fun setContinuation(actionId: java.util.UUID, to: ProposedContinuation, claimedAt: java.time.Instant? = null) {
        val all = actions
        actionsJson = StoredActions.write(
            all.map { if (it.id == actionId) it.copy(continuation = to, continuationClaimedAt = claimedAt) else it },
        )
    }

    /** Replaces the pending operations [newer] proposes again, so only the latest card can be confirmed. */
    fun supersede(newer: List<ProposedAction>) {
        val all = actions
        val updated = all.map { old ->
            if (old.state == ProposedActionState.PENDING && newer.any { it.replaces(old) }) old.copy(state = ProposedActionState.SUPERSEDED) else old
        }
        if (updated != all) actionsJson = StoredActions.write(updated)
    }

    /** The same `write` about the same [subject], or [old] names none yet. */
    private fun ProposedAction.replaces(old: ProposedAction): Boolean {
        if (kind != AssistantActionKind.WRITE || actionId != old.actionId) return false
        // A change of an existing record: the same record, whatever the values.
        if (changesARecord()) return subject() == old.subject()
        // No required value to compare (an invitation's e-mail is typed in the card): only an exact repeat replaces.
        if (old.fields.none { it.required }) return old.personalParams.isEmpty() && params == old.params
        val theirs = old.subject()
        return theirs == null || theirs == subject()
    }

    enum class Settled { DONE, FINAL, NOT_HERE }

    /** The owner's rating of this reply (a thumbs up or down); null when not rated. Never anything the person typed. */
    @Column(name = "feedback_rating") var feedbackRating: String? = null
        protected set

    @Column(name = "feedback_reason") var feedbackReason: String? = null
        protected set

    @Column(name = "feedback_at") var feedbackAt: Instant? = null
        protected set

    /** Rates this reply, replacing any earlier rating. A reason is kept only with a thumbs down. */
    fun rate(rating: FeedbackRating, reason: FeedbackReason?, now: Instant) {
        feedbackRating = rating.wireName
        feedbackReason = reason?.takeIf { rating == FeedbackRating.DOWN }?.wireName
        feedbackAt = now
    }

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

/** The owner's verdict on an assistant reply. */
enum class FeedbackRating(val wireName: String) {
    UP("up"), DOWN("down");

    companion object {
        fun of(wireName: String?): FeedbackRating? = entries.firstOrNull { it.wireName == wireName }
    }
}

/** Why a reply got a thumbs down. */
enum class FeedbackReason(val wireName: String) {
    WRONG("wrong"), INCOMPLETE("incomplete"), NOT_USEFUL("not_useful"), UNCLEAR("unclear"), OTHER("other");

    companion object {
        fun of(wireName: String?): FeedbackReason? = entries.firstOrNull { it.wireName == wireName }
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
