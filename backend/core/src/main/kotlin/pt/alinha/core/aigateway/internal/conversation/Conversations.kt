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
import pt.alinha.core.aigateway.AiTurn
import pt.alinha.core.aigateway.AiTurnRole
import pt.alinha.core.aigateway.internal.AiRejections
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
     * Asks the AI about [text] (already validated) outside any transaction, with the earlier turns, then stores the
     * question and its reply together. When the AI Service is unavailable nothing is stored and the exception reaches
     * the caller (503): the page keeps the question to send again, so a retry never stores it twice, and the history
     * never holds a question without its answer.
     */
    fun send(caller: Caller, id: UUID, text: String): ConversationView {
        val asked = tx.execute { prepare(caller, id, text) }!!
        val answer = try {
            Answer(ai.ask(AiQuestionRequest(text, history = asked.history, includeOrganizationContext = true)), null)
        } catch (rejected: AiDraftRejectedException) {
            // Like the core's assistant: a reply that fails the checks is "not covered", not an outage.
            log.info("Assistant reply rejected ({}): stored as not answered", rejected.reason)
            Answer(null, rejected)
        }
        return tx.execute { storeExchange(caller, id, text, asked.held, answer) }!!
    }

    /**
     * Approves every held reply of a conversation another person owns. [editedText], when given, replaces the text of
     * the latest held reply only; earlier held replies are released as the AI wrote them (the page shows one at a
     * time). The row is locked, so a reply stored meanwhile is either seen here or held again after this review.
     */
    fun review(caller: Caller, id: UUID, editedText: String?, message: String?): ConversationView = tx.execute {
        val conversation = visible(caller, id, lock = true)
        // "AI drafts, humans decide": a person never approves a draft to themselves (ADR 0016).
        if (conversation.ownerSub == caller.sub) throw SelfReviewException()
        if (conversation.status != ConversationStatus.AWAITING_REVIEW) throw NotAwaitingReviewException()
        val all = messages.findByConversationIdOrderByCreatedAtAscIdAsc(id)
        // What the reviewer saw stays theirs to see; what the person asks later is private unless held (ADR 0016).
        sharedWith(caller, conversation, all).forEach { it.share() }
        val held = all.filter { it.heldForReview }
        val latest = held.lastOrNull()
        held.forEach { it.release(if (it === latest) editedText else null) }
        val now = clock.instant()
        message?.let {
            messages.save(Message(UUID.randomUUID(), id, MessageRole.CONSULTANT, caller.sub, it, createdAt = now, shared = true))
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

    /** The AI's checked reply, or why the output checks refused it. */
    private data class Answer(val draft: AiDraft?, val rejected: AiDraftRejectedException?)

    /** Checks the caller owns the conversation and reads what the AI is sent; stores nothing. */
    private fun prepare(caller: Caller, id: UUID, text: String): Asked {
        val conversation = owned(caller, id)
        val all = messages.findByConversationIdOrderByCreatedAtAscIdAsc(id)
        return Asked(historyOf(all), holds(caller, conversation, text, all))
    }

    /**
     * Whether the reply to [text] waits for review. A reviewer's own conversation never does: the person drafting is
     * already the consultant, and the review protects the client (RNF12, ADR 0016).
     */
    private fun holds(caller: Caller, conversation: Conversation, text: String, all: List<Message>): Boolean {
        if (caller.reviewer) return false
        val previousQuestion = all.lastOrNull { it.role == MessageRole.USER }?.text
        val lastHeldQuestion = all.lastOrNull { it.role == MessageRole.USER && it.shared && ReviewRule.isDraftRequest(it.text) }?.text
        return ReviewRule.holdsReply(
            conversation.kind, text, previousQuestion,
            awaitingReviewOf = lastHeldQuestion.takeIf { conversation.status == ConversationStatus.AWAITING_REVIEW },
        )
    }

    private fun storeExchange(caller: Caller, id: UUID, text: String, prepared: Boolean, answer: Answer): ConversationView {
        val draft = answer.draft
        // Deleted meanwhile: a 404, and nothing to attach the exchange to.
        val conversation = owned(caller, id, lock = true)
        // A reply longer than a message may hold is not cut mid-sentence: it is "not answered", like a refused one.
        val notAnswered = draft == null || draft.notAnswered || draft.text.length > MAX_MESSAGE_CHARS
        // Checked again under the lock: a draft request stored meanwhile (another tab) holds this reply too. And a
        // reply shaped like a document is held whatever was asked: the question rule fails open on unknown wording.
        val held = prepared ||
            holds(caller, conversation, text, messages.findByConversationIdOrderByCreatedAtAscIdAsc(id)) ||
            (!caller.reviewer && !notAnswered && ReviewRule.looksLikeDocument(draft!!.text))
        val now = clock.instant()
        val question = messages.save(
            Message(UUID.randomUUID(), id, MessageRole.USER, caller.sub, text, createdAt = now, shared = held),
        )
        conversation.nameAfter(text)
        audit.record(MESSAGE_SENT, ENTITY, id.toString(), mapOf("messageId" to question.id.toString()))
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
                // After the question, so both sort in the order they were written.
                createdAt = now.plusNanos(1_000),
                shared = held,
            ),
        )
        conversation.touch(now)
        // The provenance (RNF14) goes with this event: no separate `ai.draft.created` for the same reply.
        audit.record(
            MESSAGE_ANSWERED, ENTITY, id.toString(),
            mapOf("messageId" to reply.id.toString(), "notAnswered" to notAnswered, "heldForReview" to held),
            draft?.provenance(),
        )
        // A run of refusals is the signal of a prompt-injection attempt: recorded like the core's assistant, no text.
        answer.rejected?.let {
            audit.record(AiRejections.ASSISTANT_REJECTED, ENTITY, id.toString(), AiRejections.details(it), null)
        }
        if (held && conversation.holdForReview()) {
            events.publishEvent(
                ConversationSubmittedForReview(tenants.current(), correlation.current(), now, id, conversation.ownerSub),
            )
        }
        return view(conversation, caller)
    }

    /**
     * Only what the person was shown, as question-and-answer pairs: a question whose reply is held (or missing) is
     * left out with it, so the history never has two questions in a row. Consultant messages are never sent.
     */
    private fun historyOf(all: List<Message>): List<AiTurn> {
        val exchange = all.filter { it.role != MessageRole.CONSULTANT }
        return exchange.mapIndexedNotNull { index, message ->
            when (message.role) {
                MessageRole.USER -> exchange.getOrNull(index + 1)
                    ?.takeIf { it.role == MessageRole.ASSISTANT && !it.heldForReview }
                    ?.let { AiTurn(AiTurnRole.USER, message.text) }
                MessageRole.ASSISTANT -> if (message.heldForReview) null else AiTurn(AiTurnRole.ASSISTANT, message.text)
                MessageRole.CONSULTANT -> null
            }
        }
    }

    private fun view(conversation: Conversation, caller: Caller) =
        Views.of(organizationLabels, conversation, sharedMessages(conversation, caller), caller.sub, caller.reviewer)

    /**
     * The owner sees every message. A consultant reviewing someone else's conversation sees all of it until its first
     * review; after that, only the `shared` messages: what reviewers saw at a review, and the exchanges held since.
     * What the person asks in between is theirs again (ADR 0016).
     */
    private fun sharedMessages(conversation: Conversation, caller: Caller): List<Message> =
        sharedWith(caller, conversation, messages.findByConversationIdOrderByCreatedAtAscIdAsc(conversation.id))

    private fun sharedWith(caller: Caller, conversation: Conversation, all: List<Message>): List<Message> {
        if (conversation.ownerSub == caller.sub || conversation.reviewedAt == null) return all
        return all.filter { it.shared }
    }

    /** Visible to [caller]: theirs, or (for a reviewer) one sent for review. Anything else is a 404. */
    private fun visible(caller: Caller, id: UUID, lock: Boolean = false): Conversation {
        val conversation = find(id, lock) ?: throw ConversationNotFoundException()
        val shared = caller.reviewer && conversation.status in REVIEWABLE
        if (conversation.ownerSub != caller.sub && !shared) throw ConversationNotFoundException()
        return conversation
    }

    /** Only the owner sends, renames or deletes; to anyone else it does not exist. */
    private fun owned(caller: Caller, id: UUID, lock: Boolean = false): Conversation {
        val conversation = find(id, lock) ?: throw ConversationNotFoundException()
        if (conversation.ownerSub != caller.sub) throw ConversationNotFoundException()
        return conversation
    }

    private fun find(id: UUID, lock: Boolean) = if (lock) conversations.findLockedById(id) else conversations.findById(id)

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
        /** `assistant_message.text`'s check constraint. */
        const val MAX_MESSAGE_CHARS = 20_000
        val REVIEWABLE = setOf(ConversationStatus.AWAITING_REVIEW, ConversationStatus.REVIEWED)
    }
}
