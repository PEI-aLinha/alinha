package pt.alinha.core.aigateway.internal.conversation.portfolio

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.ColumnTransformer
import pt.alinha.core.aigateway.ProposedAction
import pt.alinha.core.aigateway.ProposedActionState
import pt.alinha.core.aigateway.internal.conversation.Message
import pt.alinha.core.aigateway.internal.conversation.StoredActions
import pt.alinha.core.aigateway.internal.conversation.Topics
import pt.alinha.core.aigateway.internal.conversation.replaces
import java.time.Instant
import java.util.UUID

/**
 * A consultant's conversation with the portfolio assistant (ADR 0028). It belongs to the person ([ownerSub], the token's
 * `sub`), not to an organization: no tenant filter applies, so every query names the owner.
 */
@Entity
@Table(schema = "core", name = "portfolio_conversation")
class PortfolioConversation(
    @Id val id: UUID,
    @Column(name = "owner_sub", nullable = false, updatable = false) val ownerSub: String,
    @Column(name = "created_at", nullable = false, updatable = false) val createdAt: Instant,
    topic: String? = null,
) {
    @Column var topic: String? = topic
        protected set

    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = createdAt
        protected set

    @Column(name = "last_activity_at", nullable = false) var lastActivityAt: Instant = createdAt
        protected set

    fun nameAfter(question: String) {
        if (topic == null) topic = Topics.fromQuestion(question)
    }

    fun touch(now: Instant) {
        updatedAt = now
        lastActivityAt = now
    }
}

/** One message of a [PortfolioConversation]: the consultant's question or the assistant's answer. */
@Entity
@Table(schema = "core", name = "portfolio_message")
class PortfolioMessage(
    @Id val id: UUID,
    @Column(name = "conversation_id", nullable = false, updatable = false) val conversationId: UUID,
    @Column(nullable = false, updatable = false) val role: String,
    @Column(nullable = false, updatable = false) val text: String,
    @Column(nullable = false, updatable = false) val sources: Array<String> = emptyArray(),
    /** The label each of [sources] had when the answer was given (a client's name is in it), same order; empty for an old row. */
    @Column(name = "source_labels", nullable = false, updatable = false) val sourceLabels: Array<String> = emptyArray(),
    @Column(name = "not_answered", nullable = false, updatable = false) val notAnswered: Boolean = false,
    @Column(name = "created_at", nullable = false, updatable = false) val createdAt: Instant,
    actions: List<ProposedAction> = emptyList(),
) {
    /**
     * The operations proposed with this answer, each naming its client (ADR 0030), as the per-client assistant stores them
     * (`jsonb`, written with a cast) with the state the consultant gave them.
     */
    @Column(name = "actions", nullable = false, columnDefinition = "jsonb")
    @ColumnTransformer(read = "actions::text", write = "cast(? as jsonb)")
    var actionsJson: String = StoredActions.write(actions)
        protected set

    val actions: List<ProposedAction> get() = StoredActions.read(actionsJson)

    /** Records what the consultant did with card [actionId]; a card that is no longer pending is [Message.Settled.FINAL]. */
    fun settle(actionId: UUID, state: ProposedActionState, amend: (ProposedAction) -> ProposedAction = { it }): Message.Settled {
        val all = actions
        val found = all.firstOrNull { it.id == actionId } ?: return Message.Settled.NOT_HERE
        // A card replaced while the person was confirming it: the write happened, so it is still recorded.
        val lateWrite = found.state == ProposedActionState.SUPERSEDED && state == ProposedActionState.EXECUTED
        if (found.state != ProposedActionState.PENDING && !lateWrite) return Message.Settled.FINAL
        actionsJson = StoredActions.write(all.map { if (it.id == actionId) amend(it).copy(state = state) else it })
        return Message.Settled.DONE
    }

    /** Replaces the pending operations [newer] proposes again, so only the latest card can be confirmed. */
    fun supersede(newer: List<ProposedAction>) {
        val all = actions
        val updated = all.map { old ->
            if (old.state == ProposedActionState.PENDING && newer.any { it.replaces(old) }) old.copy(state = ProposedActionState.SUPERSEDED) else old
        }
        if (updated != all) actionsJson = StoredActions.write(updated)
    }

    companion object {
        const val USER = "user"
        const val ASSISTANT = "assistant"
    }
}

/** The audit entry of a portfolio write: ids and flags only, never text. Written by [PortfolioAudit]. */
@Entity
@Table(schema = "core", name = "portfolio_audit_event")
class PortfolioAuditEvent(
    @Id val id: UUID,
    @Column(nullable = false, updatable = false) val actor: String,
    @Column(nullable = false, updatable = false) val action: String,
    @Column(name = "entity_id", nullable = false, updatable = false) val entityId: String,
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @Column(nullable = false, updatable = false, columnDefinition = "jsonb") val details: Map<String, Any?>,
    @Column(name = "occurred_at", nullable = false, updatable = false) val occurredAt: Instant,
)
