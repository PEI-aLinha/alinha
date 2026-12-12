package pt.alinha.core.aigateway.internal.conversation

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.aigateway.ConversationConsultantReplied
import pt.alinha.core.aigateway.ConversationHandedBack
import pt.alinha.core.aigateway.ConversationHandedOff
import pt.alinha.core.aigateway.ConversationReviewed
import pt.alinha.core.aigateway.HandoffReason
import pt.alinha.core.aigateway.ProposedAction
import pt.alinha.core.aigateway.AssistantActionKind
import pt.alinha.core.aigateway.AssistantEntity
import pt.alinha.core.aigateway.ProposedActionState
import pt.alinha.core.aigateway.ProposedContinuation
import pt.alinha.core.aigateway.internal.AssistantActions
import pt.alinha.core.aigateway.ConversationSubmittedForReview
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiGateway
import pt.alinha.core.aigateway.AiPolicyRequest
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.PolicyAnswer
import pt.alinha.core.aigateway.PolicyType
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AiTurn
import pt.alinha.core.aigateway.AiTurnRole
import pt.alinha.core.aigateway.internal.AgentResult
import pt.alinha.core.aigateway.internal.AiRejections
import pt.alinha.core.aigateway.internal.AssistantAgent
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.CorrelationContext
import pt.alinha.core.tenant.TenantContext
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** The steps of [Conversations.send] a progress listener hears about (ADR 0020). Never carries any text. */
enum class SendStage(val value: String) { RETRIEVING("retrieving"), DRAFTING("drafting"), VERIFYING("verifying") }

/** The client's question a reply is suggested for, and the turns before it (ADR 0024). */
data class SuggestionBasis(val question: String, val history: List<AiTurn>)

/** Who is calling: their token `sub`, and whether they review held replies (`conversation:review`). */
data class Caller(val sub: String, val reviewer: Boolean)

/**
 * The conversations of the current organization (#350, ADR 0016). A person sees and changes only their own; a
 * reviewer also sees the ones sent for review and the ones handed off to a consultant (ADR 0018). Every write is audited in its transaction, with ids and flags only:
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
    private val assistantActions: AssistantActions,
    @Value("\${alinha.assistant.consultant-email:}") consultantEmail: String,
    private val organizationLabels: OrganizationSourceLabels = OrganizationSourceLabels.NONE,
    /** The tool loop (ADR 0023); without it, or switched off, a question is answered by one draft. */
    private val agent: AssistantAgent? = null,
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
     *
     * The AI is not called when a consultant is in the thread (the message is stored for them), or when the person asks
     * for one ([HandoffRule]): they are pointed to the consultant's e-mail (ADR 0021). [route] is the page the
     * person is on; the AI also gets the operations it may propose, filtered by the caller's permissions (ADR 0019),
     * and may look data up with tools first (ADR 0023): [consulting] hears the label of each one run.
     */
    fun send(
        caller: Caller, id: UUID, text: String, route: String? = null,
        progress: (SendStage) -> Unit = {},
        consulting: (String) -> Unit = {},
    ): ConversationView {
        progress(SendStage.RETRIEVING)
        val asked = tx.execute { prepare(caller, id, text) }!!
        if (asked.withoutAi) return tx.execute { storeWithoutAi(caller, id, text) }!!
        progress(SendStage.DRAFTING)
        val answer = answerTo(
            AiQuestionRequest(
                text, history = asked.history, includeOrganizationContext = true,
                page = route?.takeIf { it.isNotEmpty() }, includeAssistantActions = true,
            ),
            consulting,
        )
        // Like the core's assistant: a reply that fails the checks is "not covered", not an outage.
        answer.rejected?.let { log.info("Assistant reply rejected ({}): stored as not answered", it.reason) }
        // The gateway has already run its output checks; what is left is the core's own (rejections, held-for-review).
        progress(SendStage.VERIFYING)
        return tx.execute { storeExchange(caller, id, text, asked.held, answer) }!!
    }

    /** With tools when the loop takes the question, otherwise one draft. Never in a transaction. */
    private fun answerTo(request: AiQuestionRequest, consulting: (String) -> Unit): Answer {
        val looked = agent?.answer(request, consulting = consulting) ?: AgentResult.NotUsed(fallback = false)
        val mode = when (looked) {
            is AgentResult.Answered -> return Answer(looked.draft, looked.rejected, MODE_AGENT, looked.steps, looked.tools)
            is AgentResult.NotUsed -> if (looked.fallback) MODE_TEXT_FALLBACK else MODE_TEXT
        }
        return try {
            Answer(ai.ask(request), null, mode)
        } catch (rejected: AiDraftRejectedException) {
            Answer(null, rejected, mode)
        }
    }

    /**
     * The owner asks for a person (ADR 0018): the conversation is handed off, [note] (a line for the consultant, shown
     * as written) is stored with it. Idempotent: a conversation a consultant is already in is returned as it is.
     */
    fun handoff(caller: Caller, id: UUID, note: String?): ConversationView = tx.execute {
        val conversation = owned(caller, id, lock = true)
        if (!(conversation.status == ConversationStatus.HANDED_OFF && conversation.handoffActive)) {
            val now = clock.instant()
            note?.let {
                messages.save(Message(UUID.randomUUID(), id, MessageRole.USER, caller.sub, it, createdAt = now, shared = true))
            }
            handOffNow(conversation, now.plusNanos(1_000), withNote = note != null)
        }
        view(conversation, caller)
    }!!

    /**
     * A consultant writes in a conversation that is handed off to them (ADR 0018), never in their own. Shared with the
     * person at once; nothing of the text reaches the audit trail or the event.
     */
    fun reply(caller: Caller, id: UUID, text: String): ConversationView = tx.execute {
        val conversation = visible(caller, id, lock = true)
        if (conversation.ownerSub == caller.sub) throw SelfReviewException()
        if (!(conversation.status == ConversationStatus.HANDED_OFF && conversation.handoffActive)) throw NotHandedOffException()
        val now = clock.instant()
        val saved = messages.save(
            Message(UUID.randomUUID(), id, MessageRole.CONSULTANT, caller.sub, text, createdAt = now, shared = true),
        )
        conversation.touch(now)
        audit.record(CONSULTANT_REPLIED, ENTITY, id.toString(), mapOf("messageId" to saved.id.toString()))
        events.publishEvent(ConversationConsultantReplied(tenants.current(), correlation.current(), now, id, conversation.ownerSub))
        view(conversation, caller)
    }!!

    /**
     * The consultant is done: the assistant answers again (ADR 0018). A reply still held for review keeps the
     * conversation `awaiting_review`, so it is never left unreachable.
     */
    fun handback(caller: Caller, id: UUID): ConversationView = tx.execute {
        val conversation = visible(caller, id, lock = true)
        if (conversation.ownerSub == caller.sub) throw SelfReviewException()
        if (!(conversation.status == ConversationStatus.HANDED_OFF && conversation.handoffActive)) throw NotHandedOffException()
        val now = clock.instant()
        val all = messages.findByConversationIdOrderByCreatedAtAscIdAsc(id)
        val held = all.any { it.heldForReview }
        // Everything the consultant saw stays theirs to see; what the person asks from now on is private again.
        all.forEach { it.share() }
        conversation.handBack(now, held)
        messages.save(notice(id, HANDBACK_NOTICE, now))
        conversation.touch(now)
        audit.record(HANDED_BACK, ENTITY, id.toString(), mapOf("heldReplies" to held))
        events.publishEvent(ConversationHandedBack(tenants.current(), correlation.current(), now, id, conversation.ownerSub))
        view(conversation, caller)
    }!!

    /**
     * What the person did with a proposed action (ADR 0019): the shell reports it after calling the action's own
     * endpoint (`executed` or `failed`) or when the card is closed (`dismissed`). Final: a second report is refused.
     * The write itself was audited by its own plugin; this audits only the outcome, with ids.
     */
    fun reportActionResult(
        caller: Caller,
        id: UUID,
        actionId: UUID,
        outcome: ProposedActionState,
        values: Map<String, Any?>? = null,
    ): ConversationView = tx.execute {
        require(outcome != ProposedActionState.PENDING) { "an outcome is a final state" }
        val conversation = owned(caller, id, lock = true)
        // A held reply is not shown to the person, so its actions cannot be settled by them.
        val candidates = messages.findByConversationIdOrderByCreatedAtAscIdAsc(id)
            .filter { it.role == MessageRole.ASSISTANT && !it.heldForReview }
        var settled = false
        for (message in candidates) {
            // What the person confirmed, when they changed the card: only an executed operation has final values.
            val amend: (ProposedAction) -> ProposedAction =
                if (outcome == ProposedActionState.EXECUTED && values != null) { card -> assistantActions.amend(card, values) }
                else { card -> card }
            when (message.settle(actionId, outcome, amend)) {
                Message.Settled.DONE -> { settled = true; break }
                Message.Settled.FINAL -> throw ActionResultFinalException()
                Message.Settled.NOT_HERE -> Unit
            }
        }
        if (!settled) throw ActionNotFoundException()
        conversation.touch(clock.instant())
        audit.record(
            ACTION_PREFIX + outcome.wireName, ENTITY, id.toString(),
            mapOf("actionId" to actionId.toString(), "conversationId" to id.toString()),
        )
        view(conversation, caller)
    }!!

    /**
     * Approves every held reply of a conversation another person owns. [editedText], when given, replaces the text of
     * the latest held reply only; earlier held replies are released as the AI wrote them (the page shows one at a
     * time). The row is locked, so a reply stored meanwhile is either seen here or held again after this review.
     */
    fun review(caller: Caller, id: UUID, editedText: String?, message: String?): ConversationView = tx.execute {
        val conversation = visible(caller, id, lock = true)
        // "AI drafts, humans decide": a person never approves a draft to themselves (ADR 0016).
        if (conversation.ownerSub == caller.sub) throw SelfReviewException()
        val all = messages.findByConversationIdOrderByCreatedAtAscIdAsc(id)
        // A handed-off conversation may hold a reply (low confidence): approving it keeps the consultant in the thread.
        val handedOffWithHeld = conversation.status == ConversationStatus.HANDED_OFF && all.any { it.heldForReview }
        if (conversation.status != ConversationStatus.AWAITING_REVIEW && !handedOffWithHeld) throw NotAwaitingReviewException()
        // What the reviewer saw stays theirs to see; what the person asks later is private unless held (ADR 0016).
        sharedWith(caller, conversation, all).forEach { it.share() }
        val held = all.filter { it.heldForReview }
        val latest = held.lastOrNull()
        held.forEach { it.release(if (it === latest) editedText else null) }
        held.forEach { released -> supersedeEarlier(all.subList(0, all.indexOf(released)), released) }
        val now = clock.instant()
        message?.let {
            messages.save(Message(UUID.randomUUID(), id, MessageRole.CONSULTANT, caller.sub, it, createdAt = now, shared = true))
        }
        if (!handedOffWithHeld) conversation.markReviewed(now)
        conversation.touch(now)
        audit.record(
            REVIEWED, ENTITY, id.toString(),
            mapOf("released" to held.size, "edited" to (editedText != null), "withMessage" to (message != null)),
        )
        events.publishEvent(ConversationReviewed(tenants.current(), correlation.current(), now, id, conversation.ownerSub))
        view(conversation, caller)
    }!!

    /**
     * What a suggested reply is made from (ADR 0024): the client's last question in a conversation the reviewer may help
     * with, and the exchanges before it as the reviewer may read them. Nothing is stored. Never the reviewer's own.
     */
    fun suggestionBasis(caller: Caller, id: UUID): SuggestionBasis = tx.execute {
        val conversation = visible(caller, id)
        if (conversation.ownerSub == caller.sub) throw SelfReviewException()
        val all = sharedWith(caller, conversation, messages.findByConversationIdOrderByCreatedAtAscIdAsc(id))
        val last = all.lastOrNull { it.role == MessageRole.USER } ?: throw NothingToAnswerException()
        SuggestionBasis(last.text.take(MAX_MESSAGE_QUESTION), historyOf(all.subList(0, all.indexOf(last))))
    }!!

    /**
     * The owner rates an assistant reply (thumbs up or down); rating again replaces it. Only a reply the owner can read:
     * a held one is a notice to them, so it is a 404 like any message that is not there. Audited with ids and the rating
     * in the same transaction, never the text.
     */
    fun rate(caller: Caller, id: UUID, messageId: UUID, rating: FeedbackRating, reason: FeedbackReason?): MessageView = tx.execute {
        val conversation = owned(caller, id, lock = true)
        val message = messages.findById(messageId)?.takeIf { it.conversationId == conversation.id && !it.heldForReview }
            ?: throw MessageNotFoundException()
        if (message.role != MessageRole.ASSISTANT) throw MessageNotRatableException()
        message.rate(rating, reason, clock.instant())
        val details = linkedMapOf<String, Any?>("messageId" to messageId.toString(), "rating" to rating.wireName)
        message.feedbackReason?.let { details["reason"] = it }
        audit.record(FEEDBACK_GIVEN, ENTITY, id.toString(), details)
        Views.ownerMessage(organizationLabels, message)
    }!!

    /** How the assistant's replies were rated in this organization: counts only, for a consultant (`conversation:review`). */
    fun feedbackSummary(): AssistantFeedbackSummary {
        val counts = tx.execute { messages.feedbackCounts().map { Triple(it.rating, it.reason, it.total.toInt()) } }.orEmpty()
        val reasons = FeedbackReason.entries.associate { it.wireName to 0 }.toMutableMap().apply { put(NO_REASON, 0) }
        counts.filter { it.first == FeedbackRating.DOWN.wireName }.forEach { (_, reason, total) ->
            reasons.merge(reason?.takeIf { it in reasons } ?: NO_REASON, total, Int::plus)
        }
        return AssistantFeedbackSummary(
            up = counts.filter { it.first == FeedbackRating.UP.wireName }.sumOf { it.third },
            down = counts.filter { it.first == FeedbackRating.DOWN.wireName }.sumOf { it.third },
            reasons = reasons,
        )
    }

    /**
     * The guided policy draft (RF23): the [answers] (already validated against [policy] by the controller) go to the AI
     * Service as untrusted data, outside any transaction, and the reply is stored held for the consultant: the owner is
     * told it is waiting and never reads it before approval (RNF12, ADR 0016). Nothing is stored when the AI Service
     * fails or its answer is refused (502): the person keeps the form. Audited with ids and the policy type, never text.
     */
    fun draftPolicy(caller: Caller, id: UUID, policy: PolicyType, answers: List<PolicyAnswer>): ConversationView {
        tx.execute { requirePolicyDraft(owned(caller, id)) }
        val draft = try {
            ai.draftPolicy(AiPolicyRequest(policy, answers))
        } catch (rejected: AiDraftRejectedException) {
            log.info("Policy draft rejected ({})", rejected.reason)
            tx.executeWithoutResult {
                audit.record(AiRejections.ASSISTANT_REJECTED, ENTITY, id.toString(), AiRejections.details(rejected), null)
            }
            throw AssistantUpstreamException()
        } catch (unavailable: AiServiceUnavailableException) {
            log.warn("Policy draft unavailable (status={}, code={})", unavailable.status, unavailable.code)
            throw AssistantUpstreamException()
        }
        // A reply over what a message may hold is not cut mid-document: it is refused like any unusable draft.
        if (draft.text.isBlank() || draft.text.length > MAX_MESSAGE_CHARS) throw AssistantUpstreamException()
        return tx.execute {
            val conversation = owned(caller, id, lock = true)
            requirePolicyDraft(conversation)
            val now = clock.instant()
            // A consultant drafting in their own conversation reviews nothing for a client (as for any of their replies).
            val held = !caller.reviewer
            messages.save(
                Message(UUID.randomUUID(), id, MessageRole.USER, caller.sub, policyRequestText(policy, answers), createdAt = now, shared = held),
            )
            val reply = messages.save(
                Message(
                    id = UUID.randomUUID(), conversationId = id, role = MessageRole.ASSISTANT, authorSub = null,
                    text = draft.text, sources = draft.sources.toTypedArray(),
                    heldForReview = held,
                    createdAt = now.plusNanos(1_000),
                    shared = held,
                ),
            )
            conversation.nameAfter(policy.title)
            conversation.touch(now)
            audit.record(
                POLICY_DRAFTED, ENTITY, id.toString(),
                mapOf("messageId" to reply.id.toString(), "policyType" to policy.id, "answers" to answers.size, "heldForReview" to held),
                draft.provenance(),
            )
            if (held && conversation.holdForReview()) {
                events.publishEvent(
                    ConversationSubmittedForReview(tenants.current(), correlation.current(), now, id, conversation.ownerSub),
                )
            }
            view(conversation, caller)
        }!!
    }

    /** Only a policy conversation takes a draft, and not while a consultant is in the thread (the assistant is paused). */
    private fun requirePolicyDraft(conversation: Conversation) {
        val paused = conversation.status == ConversationStatus.HANDED_OFF && conversation.handoffActive
        if (conversation.kind != ConversationKind.POLICY_DRAFT || paused) throw NotPolicyDraftException()
    }

    /** What the person asked, as the conversation shows it: the policy and the questions they answered. */
    private fun policyRequestText(policy: PolicyType, answers: List<PolicyAnswer>): String {
        val labels = policy.questions.associate { it.id to it.label }
        val lines = answers.joinToString("\n") { "${labels[it.questionId]}: ${it.answer}" }
        return "${policy.title}\n\n$lines".take(MAX_MESSAGE_CHARS)
    }

    /** [withoutAi]: a consultant is in the thread, or the person asks for one: the AI is not called (ADR 0018). */
    private data class Asked(val history: List<AiTurn>, val held: Boolean, val withoutAi: Boolean)

    /**
     * The AI's checked reply, or why the output checks refused it; and how it was made, for the audit: the model calls
     * and each tool as `name:status`, never arguments, results or text (ADR 0023).
     */
    private data class Answer(
        val draft: AiDraft?,
        val rejected: AiDraftRejectedException?,
        val mode: String,
        val steps: Int = 1,
        val tools: List<String> = emptyList(),
    )

    /** Checks the caller owns the conversation and reads what the AI is sent; stores nothing. */
    private fun prepare(caller: Caller, id: UUID, text: String): Asked {
        val conversation = owned(caller, id)
        val all = messages.findByConversationIdOrderByCreatedAtAscIdAsc(id)
        val paused = conversation.status == ConversationStatus.HANDED_OFF && conversation.handoffActive
        return Asked(historyOf(all), holds(caller, conversation, text, all), paused || (!caller.reviewer && HandoffRule.asksForPerson(text)))
    }

    /**
     * The person's message while a consultant is in the thread, stored for the consultant, or asking for one, answered
     * with the platform's pointer to their e-mail (ADR 0021). No AI reply in either case. Checked under the lock.
     */
    private fun storeWithoutAi(caller: Caller, id: UUID, text: String): ConversationView {
        val conversation = owned(caller, id, lock = true)
        val now = clock.instant()
        val paused = conversation.status == ConversationStatus.HANDED_OFF && conversation.handoffActive
        val saved = messages.save(Message(UUID.randomUUID(), id, MessageRole.USER, caller.sub, text, createdAt = now, shared = paused))
        conversation.nameAfter(text)
        audit.record(MESSAGE_SENT, ENTITY, id.toString(), mapOf("messageId" to saved.id.toString(), "withoutAi" to true))
        if (!paused) messages.save(notice(id, CONTACT_NOTICE, now.plusNanos(1_000)))
        conversation.touch(now)
        return view(conversation, caller)
    }

    /**
     * Hands [conversation] off because its owner asked to (ADR 0018): everything said so far becomes visible to the
     * consultant, the person is told in the thread, and the event goes out after the state change. Audited with ids and
     * flags only.
     */
    private fun handOffNow(conversation: Conversation, now: Instant, withNote: Boolean) {
        val reason = HandoffReason.REQUESTED
        messages.findByConversationIdOrderByCreatedAtAscIdAsc(conversation.id).forEach { it.share() }
        if (!conversation.handOff(reason, now)) return
        messages.save(notice(conversation.id, REQUESTED_NOTICE, now))
        conversation.touch(now)
        audit.record(HANDED_OFF, ENTITY, conversation.id.toString(), mapOf("reason" to reason.wireName, "withNote" to withNote))
        events.publishEvent(ConversationHandedOff(tenants.current(), correlation.current(), now, conversation.id, conversation.ownerSub, reason))
    }

    private fun notice(conversationId: UUID, text: String, now: Instant) =
        Message(UUID.randomUUID(), conversationId, MessageRole.NOTICE, null, text, createdAt = now, shared = true)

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

    /** Only the cards the person already sees: a held reply's cards are decided when it is released. */
    private fun supersedeEarlier(earlier: List<Message>, newer: Message) {
        earlier.filter { it.role == MessageRole.ASSISTANT && !it.heldForReview }.forEach { it.supersede(newer.actions) }
    }

    private fun storeExchange(caller: Caller, id: UUID, text: String, prepared: Boolean, answer: Answer): ConversationView {
        val draft = answer.draft
        // Deleted meanwhile: a 404, and nothing to attach the exchange to.
        val conversation = owned(caller, id, lock = true)
        // A consultant joined meanwhile (another tab): the question is for them, and the assistant stays quiet.
        if (conversation.status == ConversationStatus.HANDED_OFF && conversation.handoffActive) {
            val now = clock.instant()
            val saved = messages.save(Message(UUID.randomUUID(), id, MessageRole.USER, caller.sub, text, createdAt = now, shared = true))
            audit.record(MESSAGE_SENT, ENTITY, id.toString(), mapOf("messageId" to saved.id.toString(), "withoutAi" to true))
            conversation.touch(now)
            return view(conversation, caller)
        }
        // A reply longer than a message may hold is not cut mid-sentence: it is "not answered", like a refused one.
        val notAnswered = draft == null || draft.notAnswered || draft.text.length > MAX_MESSAGE_CHARS
        // Checked again under the lock: a draft request stored meanwhile (another tab) holds this reply too. And a
        // reply shaped like a document is held whatever was asked: the question rule fails open on unknown wording.
        val before = messages.findByConversationIdOrderByCreatedAtAscIdAsc(id)
        // The AI Service's signal only suggests the consultant (ADR 0021): nothing is handed off by itself, and a
        // consultant's own conversation gets no suggestion.
        val suggested = !caller.reviewer && draft?.handoff?.suggested == true
        val held = prepared ||
            holds(caller, conversation, text, before) ||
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
                answerKind = if (notAnswered) null else draft!!.answerKind?.wireName,
                handoffSuggested = suggested,
                actions = if (notAnswered) emptyList() else continuable(draft!!.proposedActions, answer.mode),
            ),
        )
        // A held reply is not shown yet: the card the person has must stay usable.
        if (!held) supersedeEarlier(before, reply)
        conversation.touch(now)
        // The provenance (RNF14) goes with this event: no separate `ai.draft.created` for the same reply.
        audit.record(
            MESSAGE_ANSWERED, ENTITY, id.toString(),
            mapOf(
                "messageId" to reply.id.toString(), "notAnswered" to notAnswered, "heldForReview" to held,
                "handoffSuggested" to suggested, "proposedActions" to reply.actions.size,
                "mode" to answer.mode, "steps" to answer.steps, "tools" to answer.tools,
            ),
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

    /** Cards of a reply the tool loop wrote may be followed up once the person confirms them (ADR 0023, amendment). */
    private fun continuable(cards: List<ProposedAction>, mode: String): List<ProposedAction> =
        if (mode != MODE_AGENT) cards
        else cards.map { if (it.kind == AssistantActionKind.WRITE) it.copy(continuation = ProposedContinuation.AVAILABLE) else it }

    /** What a continuation is built from, all of it the core's own: [known] are the records the confirmed card is about. */
    private data class Continuation(val history: List<AiTurn>, val question: String, val known: List<AssistantEntity>)

    /**
     * After the person confirmed a card and the shell reported it `executed`, the assistant goes on in the same
     * conversation (ADR 0023, amendment): one more turn of the tool loop, with the core's own account of what was
     * confirmed as the question, never stored as a message of the person's. [createdRecordId], what the shell says the
     * endpoint returned, is only the id of a record the card's operation creates (a UUID, nothing else is read from the
     * browser). At most once per card: another request is a 409. A card that was not executed, a handed off
     * conversation, or a loop that is off or answers without tools leave the conversation as it is (the card may still
     * continue later). The AI is called outside any transaction; nothing is stored if it is unavailable (503).
     */
    fun continueAfter(
        caller: Caller, id: UUID, actionId: UUID, createdRecordId: String?,
        progress: (SendStage) -> Unit = {},
        consulting: (String) -> Unit = {},
    ): ConversationView {
        // No `retrieving` stage: nothing is looked up in the legislation for this turn.
        val loop = agent?.takeIf { it.enabled }
        val plan = tx.execute { prepareContinuation(caller, id, actionId, createdRecordId, claim = loop != null) }!!
        if (plan == null || loop == null) return unchanged(caller, id)
        // The card is claimed: whatever happens next but a stored continuation gives it back.
        val looked = try {
            progress(SendStage.DRAFTING)
            val request = AiQuestionRequest(
                plan.question, history = plan.history, includeOrganizationContext = true, includeAssistantActions = true,
            )
            loop.answer(request, plan.known, consulting)
        } catch (failure: Throwable) {
            releaseClaim(id, actionId, failure)
            throw failure
        }
        if (looked !is AgentResult.Answered) {
            releaseClaim(id, actionId, null)
            return unchanged(caller, id)
        }
        return try {
            progress(SendStage.VERIFYING)
            tx.execute { storeContinuation(caller, id, actionId, looked) }!!
        } catch (failure: Throwable) {
            releaseClaim(id, actionId, failure)
            throw failure
        }
    }

    /** Gives the card back to [ProposedContinuation.AVAILABLE] if this request still holds it; never hides the original failure. */
    private fun releaseClaim(id: UUID, actionId: UUID, original: Throwable?) {
        try {
            tx.executeWithoutResult {
                val conversation = conversations.findLockedById(id) ?: return@executeWithoutResult
                val holder = messages.findByConversationIdOrderByCreatedAtAscIdAsc(id)
                    .firstOrNull { it.role == MessageRole.ASSISTANT && it.card(actionId) != null } ?: return@executeWithoutResult
                if (holder.card(actionId)!!.continuation == ProposedContinuation.IN_PROGRESS) {
                    holder.setContinuation(actionId, ProposedContinuation.AVAILABLE)
                    conversation.touch(clock.instant())
                }
            }
        } catch (error: RuntimeException) {
            log.warn("Cannot release the continuation claim of a card ({}); it expires after {}", error.javaClass.simpleName, CLAIM_LEASE)
            original?.addSuppressed(error)
        }
    }

    private fun unchanged(caller: Caller, id: UUID): ConversationView = tx.execute { view(owned(caller, id), caller) }!!

    /** The card it is about, checked; null when there is nothing to do now (a consultant is in the thread, or no continuation). */
    private fun prepareContinuation(caller: Caller, id: UUID, actionId: UUID, recordId: String?, claim: Boolean): Continuation? {
        // Locked: two requests for one card cannot both pass this point as the one that runs the model.
        val conversation = owned(caller, id, lock = true)
        val all = messages.findByConversationIdOrderByCreatedAtAscIdAsc(id)
        val card = cardOf(all, actionId)
        if (card.state != ProposedActionState.EXECUTED || card.continuation == ProposedContinuation.DONE) throw ActionNotContinuableException()
        val now = clock.instant()
        if (card.continuation == ProposedContinuation.IN_PROGRESS && !claimExpired(card, now)) throw ActionNotContinuableException()
        val takeable = card.continuation == ProposedContinuation.AVAILABLE || card.continuation == ProposedContinuation.IN_PROGRESS
        val paused = conversation.status == ConversationStatus.HANDED_OFF && conversation.handoffActive
        if (!takeable || paused || !claim) return null
        all.first { it.card(actionId) != null && it.role == MessageRole.ASSISTANT && !it.heldForReview }
            .setContinuation(actionId, ProposedContinuation.IN_PROGRESS, now)
        val known = assistantActions.recordsOf(card, recordId)
        return Continuation(historyOf(all), continuationText(card), known)
    }

    /** A held reply is not shown to the person, so its cards are not theirs to confirm or continue. */
    private fun cardOf(all: List<Message>, actionId: UUID): ProposedAction =
        all.filter { it.role == MessageRole.ASSISTANT && !it.heldForReview }.firstNotNullOfOrNull { it.card(actionId) }
            ?: throw ActionNotFoundException()

    /** A claim whose request died (crash, lost connection) is void after the lease. */
    private fun claimExpired(card: ProposedAction, now: java.time.Instant): Boolean =
        card.continuationClaimedAt?.let { it.plus(CLAIM_LEASE) <= now } ?: true

    /**
     * The platform's own words in the person's voice: only what was confirmed, by the catalogue's own title. No record
     * name or other stored text goes in: the records reach the model as entities, which it treats as data.
     */
    private fun continuationText(card: ProposedAction): String {
        return "Confirmei a operação «${card.title}» e já está feita. " +
            "Diga numa só frase o que ficou feito. Se o meu pedido anterior tinha um passo seguinte, proponha-o agora."
    }

    /** Stores the continuation and marks the card in one transaction; a reply that is not usable is dropped, the card is still spent. */
    private fun storeContinuation(caller: Caller, id: UUID, actionId: UUID, answer: AgentResult.Answered): ConversationView {
        val conversation = owned(caller, id, lock = true)
        val all = messages.findByConversationIdOrderByCreatedAtAscIdAsc(id)
        val cardMessage = all.firstOrNull { it.role == MessageRole.ASSISTANT && !it.heldForReview && it.card(actionId) != null }
            ?: throw ActionNotFoundException()
        // Checked again under the lock: the claim is still ours (it is gone if it expired and another request took the card).
        if (cardMessage.card(actionId)!!.continuation != ProposedContinuation.IN_PROGRESS) throw ActionNotContinuableException()
        // A consultant joined meanwhile: the assistant stays quiet, and the card may continue when it is handed back.
        if (conversation.status == ConversationStatus.HANDED_OFF && conversation.handoffActive) return view(conversation, caller)
        val draft = answer.draft
        val usable = draft != null && !draft.notAnswered && draft.text.length <= MAX_MESSAGE_CHARS &&
            (caller.reviewer || !ReviewRule.looksLikeDocument(draft.text))
        val now = clock.instant()
        val reply = if (usable) messages.save(
            Message(
                id = UUID.randomUUID(), conversationId = id, role = MessageRole.ASSISTANT, authorSub = null,
                text = draft!!.text,
                sources = (draft.sources + draft.organizationSources.map { it.id }).toTypedArray(),
                createdAt = now, answerKind = draft.answerKind?.wireName,
                actions = continuable(draft.proposedActions, MODE_AGENT),
            ),
        ) else null
        reply?.let { supersedeEarlier(all, it) }
        cardMessage.markContinued(actionId)
        conversation.touch(now)
        audit.record(
            ACTION_CONTINUED, ENTITY, id.toString(),
            buildMap {
                put("actionId", actionId.toString())
                reply?.let { put("messageId", it.id.toString()) }
                put("stored", usable)
                put("proposedActions", reply?.actions?.size ?: 0)
                put("steps", answer.steps)
                put("tools", answer.tools)
            },
            draft?.provenance(),
        )
        answer.rejected?.let { audit.record(AiRejections.ASSISTANT_REJECTED, ENTITY, id.toString(), AiRejections.details(it), null) }
        return view(conversation, caller)
    }

    /**
     * Only what the person was shown, as question-and-answer pairs: a question whose reply is held (or missing) is
     * left out with it, so the history never has two questions in a row. Consultant messages are never sent.
     */
    private fun historyOf(all: List<Message>): List<AiTurn> {
        val exchange = all.filter { it.role != MessageRole.CONSULTANT && it.role != MessageRole.NOTICE }
        return exchange.mapIndexedNotNull { index, message ->
            when (message.role) {
                MessageRole.USER -> exchange.getOrNull(index + 1)
                    ?.takeIf { it.role == MessageRole.ASSISTANT && !it.heldForReview }
                    ?.let { AiTurn(AiTurnRole.USER, message.text) }
                MessageRole.ASSISTANT -> if (message.heldForReview) null else AiTurn(AiTurnRole.ASSISTANT, message.text)
                MessageRole.CONSULTANT, MessageRole.NOTICE -> null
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
        const val HANDED_OFF = "assistant.conversation-handed-off"
        const val HANDED_BACK = "assistant.conversation-handed-back"
        const val CONSULTANT_REPLIED = "assistant.consultant-replied"
        /** Followed by the outcome: `assistant.action-executed`, `-dismissed`, `-failed`. */
        const val ACTION_PREFIX = "assistant.action-"
        /** The assistant went on by itself after a confirmed card (ADR 0023, amendment). */
        val CLAIM_LEASE: java.time.Duration = java.time.Duration.ofMinutes(5)
        const val ACTION_CONTINUED = "assistant.action-continued"
        const val FEEDBACK_GIVEN = "assistant.message-rated"
        const val POLICY_DRAFTED = "assistant.policy-drafted"
        /** The summary's bucket for a thumbs down given without a reason. */
        const val NO_REASON = "none"
        const val MODE_AGENT = "agent"
        const val MODE_TEXT = "text"
        const val MODE_TEXT_FALLBACK = "text-fallback"
        const val REQUESTED_NOTICE =
            "Passámos a conversa à equipa de consultoria. Um consultor vai responder aqui assim que possível; até lá, o assistente não responde."
        const val CONTACT_NOTICE =
            "Para falar com a equipa de consultoria, envie um e-mail pelo botão «Falar com a equipa de consultoria», no fundo desta janela."
        const val HANDBACK_NOTICE = "A equipa de consultoria devolveu a conversa ao assistente. Pode continuar a perguntar."
        const val EXPIRED = "assistant.conversations-expired"
        const val NOT_ANSWERED_TEXT =
            "Não tenho essa informação na legislação de referência da plataforma. Pergunte à equipa de consultoria."
        /** `assistant_message.text`'s check constraint. */
        const val MAX_MESSAGE_CHARS = 20_000
        /** The question endpoints' limit: what a suggested reply answers is cut to it. */
        const val MAX_MESSAGE_QUESTION = 1000
        val REVIEWABLE = setOf(ConversationStatus.AWAITING_REVIEW, ConversationStatus.REVIEWED, ConversationStatus.HANDED_OFF)
    }
}
