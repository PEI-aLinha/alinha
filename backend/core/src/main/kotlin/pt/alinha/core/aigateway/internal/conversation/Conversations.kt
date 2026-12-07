package pt.alinha.core.aigateway.internal.conversation

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.aigateway.ConversationReviewed
import pt.alinha.core.aigateway.ConversationSubmittedForReview
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiGateway
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.aigateway.AiTurn
import pt.alinha.core.aigateway.AiTurnRole
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.CorrelationContext
import pt.alinha.core.tenant.TenantContext
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** Who is calling: their token `sub`, and whether they review held replies (`conversation:review`). */
data class Caller(val sub: String, val reviewer: Boolean)

/**
 * The conversations of the current organization (#350, ADR 0016). A person sees and changes only their own; a
 * reviewer also sees the ones sent for review. Every write is audited in its transaction, with ids and flags only:
 * never a message's text or the topic (RNF14). The AI is called outside any transaction.
 */
@Service
class Conversations(
    private val conversations: ConversationRepository,
    private val messages: MessageRepository,
    private val ai: AiGateway,
    private val audit: AuditTrail,
    private val tenants: TenantContext,
    private val correlation: CorrelationContext,
    private val events: ApplicationEventPublisher,
    private val contacts: ConsultantContacts,
    private val tx: TransactionOperations,
    @Value("\${alinha.assistant.consultant-email:}") consultantEmail: String,
    private val organizationLabels: OrganizationSourceLabels = OrganizationSourceLabels.NONE,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val platformConsultant = consultantEmail.ifBlank { null }
    private val log = LoggerFactory.getLogger(javaClass)

    fun list(caller: Caller): ConversationList {
        val views = tx.execute {
            val found = if (caller.reviewer) {
                conversations.findByOwnerSubOrStatusInOrderByUpdatedAtDesc(caller.sub, REVIEWABLE)
            } else {
                conversations.findByOwnerSubOrderByUpdatedAtDesc(caller.sub)
            }
            val byConversation = if (found.isEmpty()) emptyMap()
            else messages.findByConversationIdInOrderByCreatedAtAscIdAsc(found.map { it.id }).groupBy { it.conversationId }
            found.map {
                val shared = sharedWith(caller, it, byConversation[it.id].orEmpty())
                Views.of(organizationLabels, it, shared, caller.sub, caller.reviewer)
            }
        }.orEmpty()
        return ConversationList(consultantEmail(), views)
    }

    fun create(caller: Caller, kind: ConversationKind): ConversationView = tx.execute {
        val now = clock.instant()
        val saved = conversations.save(Conversation(UUID.randomUUID(), caller.sub, kind, now))
        audit.record(CREATED, ENTITY, saved.id.toString(), mapOf("kind" to kind.value))
        Views.of(organizationLabels, saved, emptyList(), caller.sub, caller.reviewer)
    }!!

    fun rename(caller: Caller, id: UUID, topic: String): ConversationView = tx.execute {
        val conversation = owned(caller, id)
        conversation.rename(topic, clock.instant())
        audit.record(RENAMED, ENTITY, id.toString())
        view(conversation, caller)
    }!!

    fun delete(caller: Caller, id: UUID) {
        tx.executeWithoutResult {
            conversations.delete(owned(caller, id))
            audit.record(DELETED, ENTITY, id.toString())
        }
    }

    /**
     * Stores [text] (already validated), asks the AI outside any transaction with the earlier turns, and stores its
     * reply. When the AI Service is unavailable the question stays and the exception reaches the caller (503).
     */
    fun send(caller: Caller, id: UUID, text: String): ConversationView {
        val asked = tx.execute { storeQuestion(caller, id, text) }!!
        val draft: AiDraft? = try {
            ai.ask(AiQuestionRequest(text, history = asked.history, includeOrganizationContext = true))
        } catch (rejected: AiDraftRejectedException) {
            // Like the core's assistant: a reply that fails the checks is "not covered", not an outage.
            log.info("Assistant reply rejected ({}): stored as not answered", rejected.reason)
            null
        }
        return tx.execute { storeReply(caller, id, asked.held, draft) }!!
    }

    fun review(caller: Caller, id: UUID, editedText: String?, message: String?): ConversationView = tx.execute {
        val conversation = visible(caller, id)
        if (conversation.status != ConversationStatus.AWAITING_REVIEW) throw NotAwaitingReviewException()
        val held = messages.findByConversationIdOrderByCreatedAtAscIdAsc(id).filter { it.heldForReview }
        val latest = held.lastOrNull()
        held.forEach { it.release(if (it === latest) editedText else null) }
        val now = clock.instant()
        message?.let {
            messages.save(Message(UUID.randomUUID(), id, MessageRole.CONSULTANT, caller.sub, it, createdAt = now))
        }
        conversation.markReviewed(now)
        conversation.touch(now)
        audit.record(
            REVIEWED, ENTITY, id.toString(),
            mapOf("released" to held.size, "edited" to (editedText != null), "withMessage" to (message != null)),
        )
        events.publishEvent(ConversationReviewed(tenants.current(), correlation.current(), now, id, conversation.ownerSub))
        view(conversation, caller)
    }!!

    private data class Asked(val history: List<AiTurn>, val held: Boolean)

    private fun storeQuestion(caller: Caller, id: UUID, text: String): Asked {
        val conversation = owned(caller, id)
        // Only what the person was shown: their questions and released replies, never held or consultant text.
        val history = messages.findByConversationIdOrderByCreatedAtAscIdAsc(id).mapNotNull { turn(it) }
        val now = clock.instant()
        val question = messages.save(Message(UUID.randomUUID(), id, MessageRole.USER, caller.sub, text, createdAt = now))
        conversation.nameAfter(text)
        conversation.touch(now)
        audit.record(MESSAGE_SENT, ENTITY, id.toString(), mapOf("messageId" to question.id.toString()))
        return Asked(history, ReviewRule.holdsReply(conversation.kind, text))
    }

    private fun storeReply(caller: Caller, id: UUID, held: Boolean, draft: AiDraft?): ConversationView {
        // Deleted meanwhile: nothing to attach the reply to.
        val conversation = owned(caller, id)
        val notAnswered = draft == null || draft.notAnswered
        val now = clock.instant()
        val reply = messages.save(
            Message(
                id = UUID.randomUUID(),
                conversationId = id,
                role = MessageRole.ASSISTANT,
                authorSub = null,
                // The "not covered" answer is the platform's own sentence, without sources (as the core's assistant).
                text = if (notAnswered) NOT_ANSWERED_TEXT else draft!!.text,
                // Legislation references, then the organization sections it cited (`org:<id>`, ADR 0017).
                sources = if (notAnswered) emptyArray()
                else (draft!!.sources + draft.organizationSources.map { it.id }).toTypedArray(),
                notAnswered = notAnswered,
                heldForReview = held,
                createdAt = now,
            ),
        )
        conversation.touch(now)
        draft?.let { ai.recordProvenance(it, AiTask.QUESTION, ENTITY, id.toString()) }
        audit.record(
            MESSAGE_ANSWERED, ENTITY, id.toString(),
            mapOf("messageId" to reply.id.toString(), "notAnswered" to notAnswered, "heldForReview" to held),
            draft?.provenance(),
        )
        if (held && conversation.holdForReview()) {
            events.publishEvent(
                ConversationSubmittedForReview(tenants.current(), correlation.current(), now, id, conversation.ownerSub),
            )
        }
        return view(conversation, caller)
    }

    private fun turn(message: Message): AiTurn? = when {
        message.role == MessageRole.USER -> AiTurn(AiTurnRole.USER, message.text)
        message.role == MessageRole.ASSISTANT && !message.heldForReview -> AiTurn(AiTurnRole.ASSISTANT, message.text)
        else -> null
    }

    private fun view(conversation: Conversation, caller: Caller) =
        Views.of(organizationLabels, conversation, sharedMessages(conversation, caller), caller.sub, caller.reviewer)

    /**
     * The owner sees every message. A consultant reviewing someone else's conversation sees all of it only while it
     * waits for review; once reviewed, only what was there when they approved it: what the person asks afterwards is
     * theirs again (ADR 0016).
     */
    private fun sharedMessages(conversation: Conversation, caller: Caller): List<Message> =
        sharedWith(caller, conversation, messages.findByConversationIdOrderByCreatedAtAscIdAsc(conversation.id))

    private fun sharedWith(caller: Caller, conversation: Conversation, all: List<Message>): List<Message> {
        val reviewedAt = conversation.reviewedAt
        if (conversation.ownerSub == caller.sub || conversation.status == ConversationStatus.AWAITING_REVIEW || reviewedAt == null) {
            return all
        }
        return all.filter { !it.createdAt.isAfter(reviewedAt) }
    }

    /** Visible to [caller]: theirs, or (for a reviewer) one sent for review. Anything else is a 404. */
    private fun visible(caller: Caller, id: UUID): Conversation {
        val conversation = conversations.findById(id) ?: throw ConversationNotFoundException()
        val shared = caller.reviewer && conversation.status in REVIEWABLE
        if (conversation.ownerSub != caller.sub && !shared) throw ConversationNotFoundException()
        return conversation
    }

    /** Only the owner sends, renames or deletes; to anyone else it does not exist. */
    private fun owned(caller: Caller, id: UUID): Conversation {
        val conversation = conversations.findById(id) ?: throw ConversationNotFoundException()
        if (conversation.ownerSub != caller.sub) throw ConversationNotFoundException()
        return conversation
    }

    /** A hint for "ask the consultant": an answer must not fail because the identity provider cannot be read. */
    private fun consultantEmail(): String? = try {
        contacts.consultantEmails().values.sorted().firstOrNull() ?: platformConsultant
    } catch (error: RuntimeException) {
        log.warn("Cannot read the organization's consultant email, using the platform address ({})", error.javaClass.simpleName)
        platformConsultant
    }

    companion object {
        const val ENTITY = "conversation"
        const val CREATED = "assistant.conversation-created"
        const val RENAMED = "assistant.conversation-renamed"
        const val DELETED = "assistant.conversation-deleted"
        const val MESSAGE_SENT = "assistant.message-sent"
        const val MESSAGE_ANSWERED = "assistant.message-answered"
        const val REVIEWED = "assistant.conversation-reviewed"
        const val EXPIRED = "assistant.conversations-expired"
        const val NOT_ANSWERED_TEXT =
            "Não tenho essa informação na legislação de referência da plataforma. Pergunte à equipa de consultoria."
        val REVIEWABLE = setOf(ConversationStatus.AWAITING_REVIEW, ConversationStatus.REVIEWED)
    }
}
