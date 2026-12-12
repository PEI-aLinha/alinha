package pt.alinha.core.aigateway.internal.conversation.portfolio

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.AiTurn
import pt.alinha.core.aigateway.AiTurnRole
import pt.alinha.core.aigateway.internal.AgentResult
import pt.alinha.core.aigateway.internal.AiRejections
import pt.alinha.core.aigateway.ProposedAction
import pt.alinha.core.aigateway.ProposedActionState
import pt.alinha.core.aigateway.internal.AssistantActions
import pt.alinha.core.aigateway.internal.conversation.ActionNotFoundException
import pt.alinha.core.aigateway.internal.conversation.ActionResultFinalException
import pt.alinha.core.aigateway.internal.conversation.ConversationNotFoundException
import pt.alinha.core.aigateway.internal.conversation.Message
import pt.alinha.core.aigateway.internal.conversation.ProposedActionView
import java.time.Clock
import java.time.Instant
import java.util.UUID

data class PortfolioSourceView(val id: String, val kind: String, val label: String?)

data class PortfolioMessageView(
    val id: UUID,
    val role: String,
    val text: String,
    val sources: List<PortfolioSourceView>,
    val notAnswered: Boolean,
    val aiGenerated: Boolean,
    val createdAt: Instant,
    /** The operations the assistant proposes for a client (ADR 0030): each names its client and waits for the consultant. */
    val proposedActions: List<ProposedActionView> = emptyList(),
)

data class PortfolioConversationView(
    val id: UUID,
    val topic: String?,
    val updatedAt: Instant,
    val messages: List<PortfolioMessageView>,
)

data class PortfolioConversationList(val conversations: List<PortfolioConversationView>)

/**
 * The portfolio assistant's conversations (ADR 0028): the consultant's own, read-only chat across their clients. A
 * person sees only their own (every query names the owner; a stranger's id is a plain 404). Every write is audited in
 * its transaction, by id and flags (never text, RNF14). The AI is called outside any transaction.
 */
@Service
class PortfolioConversations(
    private val conversations: PortfolioConversationRepository,
    private val messages: PortfolioMessageRepository,
    private val audit: PortfolioAudit,
    private val agent: PortfolioAssistantAgent,
    private val tools: PortfolioTools,
    private val assistantActions: AssistantActions,
    private val tx: TransactionOperations,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun list(owner: String): PortfolioConversationList = PortfolioConversationList(
        tx.execute { conversations.findByOwnerSubOrderByUpdatedAtDesc(owner).map { view(it) } }.orEmpty(),
    )

    fun get(owner: String, id: UUID): PortfolioConversationView = tx.execute { view(owned(owner, id)) }!!

    fun create(owner: String): PortfolioConversationView = tx.execute {
        val saved = conversations.save(PortfolioConversation(UUID.randomUUID(), owner, clock.instant()))
        audit.record(owner, PortfolioAudit.CREATED, saved.id)
        view(saved)
    }!!

    fun delete(owner: String, id: UUID) {
        tx.executeWithoutResult {
            if (conversations.deleteByIdAndOwner(id, owner) == 0) throw ConversationNotFoundException()
            audit.record(owner, PortfolioAudit.DELETED, id)
        }
    }

    /**
     * Stores the question and the answer. Nothing is stored when the AI Service is unavailable (the page keeps the
     * question to send again). A reply that fails the checks is stored as «not answered».
     */
    fun send(owner: String, id: UUID, text: String, consulting: (String) -> Unit = {}): PortfolioConversationView {
        val history = tx.execute { historyOf(owned(owner, id)) }!!
        val looked = agent.answer(owner, text, history, consulting)
        val answered = looked as? AgentResult.Answered
        if (looked is AgentResult.NotUsed) throw AiServiceUnavailableException(null, AiServiceUnavailableException.UNREACHABLE)
        answered?.rejected?.let { log.info("Portfolio assistant reply rejected ({}): stored as not answered", it.reason) }
        val draft = answered?.draft
        val proposals = draft?.proposedActions.orEmpty()
        return tx.execute {
            val conversation = owned(owner, id)
            val now = clock.instant()
            val question = messages.save(PortfolioMessage(UUID.randomUUID(), id, PortfolioMessage.USER, text, createdAt = now))
            val reply = messages.save(
                PortfolioMessage(
                    UUID.randomUUID(), id, PortfolioMessage.ASSISTANT,
                    text = draft?.text ?: NOT_ANSWERED_TEXT,
                    sources = draft?.let { (it.sources + it.organizationSources.map { source -> source.id }).toTypedArray() } ?: emptyArray(),
                    sourceLabels = draft?.let { (it.sources.map { _ -> "" } + it.organizationSources.map { source -> source.label }).toTypedArray() } ?: emptyArray(),
                    notAnswered = draft == null || draft.notAnswered,
                    createdAt = now.plusNanos(NANOS_AFTER),
                    actions = proposals,
                ),
            )
            // Only the latest card of an operation about the same thing for the same client can be confirmed.
            if (proposals.isNotEmpty()) messages.findByConversationIdOrderByCreatedAtAscIdAsc(id).filter { it.id != reply.id }.forEach { it.supersede(proposals) }
            conversation.nameAfter(text)
            conversation.touch(now)
            audit.record(
                owner, PortfolioAudit.MESSAGE_SENT, id,
                mapOf(
                    "messageId" to question.id.toString(), "replyId" to reply.id.toString(),
                    "steps" to answered?.steps, "tools" to answered?.tools.orEmpty(), "proposals" to proposals.size,
                    "rejected" to (answered?.rejected?.let { AiRejections.details(it) }),
                ),
            )
            view(conversation)
        }!!
    }

    /**
     * What the consultant did with a card, reported by the page (ADR 0030): `executed` after the page made the card's request for
     * its client (with `X-Alinha-Tenant`, so that client's own endpoint checked the permission and wrote its own audit entry),
     * `dismissed` or `failed`. Stored once (a second report is [ActionResultFinalException]), audited in the portfolio's trail with
     * the client's id taken from the stored card, never from the request. [values] are what the consultant typed in the card.
     */
    fun reportActionResult(owner: String, id: UUID, actionId: UUID, outcome: ProposedActionState, values: Map<String, Any?>? = null): PortfolioConversationView {
        require(outcome != ProposedActionState.PENDING) { "an outcome is a final state" }
        return tx.execute {
            val conversation = owned(owner, id)
            val amend: (ProposedAction) -> ProposedAction =
                if (outcome == ProposedActionState.EXECUTED && values != null) { card -> assistantActions.amend(card, values) } else { card -> card }
            var card: ProposedAction? = null
            for (message in messages.findByConversationIdOrderByCreatedAtAscIdAsc(id).filter { it.role == PortfolioMessage.ASSISTANT }) {
                val held = message.actions.firstOrNull { it.id == actionId }
                when (message.settle(actionId, outcome, amend)) {
                    Message.Settled.DONE -> { card = held; break }
                    Message.Settled.FINAL -> throw ActionResultFinalException()
                    Message.Settled.NOT_HERE -> Unit
                }
            }
            val settled = card ?: throw ActionNotFoundException()
            conversation.touch(clock.instant())
            audit.record(
                owner, PortfolioAudit.ACTION_PREFIX + outcome.wireName, id,
                mapOf("actionId" to actionId.toString(), "operation" to settled.actionId, "organizationId" to settled.organizationId?.toString()),
            )
            view(conversation)
        }!!
    }

    private fun owned(owner: String, id: UUID) = conversations.findByIdAndOwnerSub(id, owner) ?: throw ConversationNotFoundException()

    /** The questions and the answers the person was shown, for the model's history. */
    private fun historyOf(conversation: PortfolioConversation): List<AiTurn> =
        messages.findByConversationIdOrderByCreatedAtAscIdAsc(conversation.id).map {
            AiTurn(if (it.role == PortfolioMessage.USER) AiTurnRole.USER else AiTurnRole.ASSISTANT, it.text)
        }

    private fun view(conversation: PortfolioConversation) = PortfolioConversationView(
        conversation.id, conversation.topic, conversation.updatedAt,
        messages.findByConversationIdOrderByCreatedAtAscIdAsc(conversation.id).map { message ->
            PortfolioMessageView(
                message.id, message.role, message.text,
                message.sources.mapIndexed { index, source ->
                    if (source.startsWith(ORG_PREFIX)) PortfolioSourceView(source, "organization", labelOf(message, index, source))
                    else PortfolioSourceView(source, "legislation", null)
                },
                message.notAnswered, aiGenerated = message.role == PortfolioMessage.ASSISTANT, message.createdAt,
                proposedActions = message.actions.map(ProposedActionView::of),
            )
        },
    )

    /** The label stored with the answer (it names the client); the tool's own for a row stored before that. */
    private fun labelOf(message: PortfolioMessage, index: Int, source: String): String =
        message.sourceLabels.getOrNull(index)?.takeIf { it.isNotBlank() } ?: tools.labelOf(source) ?: FALLBACK_LABEL

    companion object {
        const val FALLBACK_LABEL = "Dados do portfolio"
        const val ORG_PREFIX = "org:"
        const val NANOS_AFTER = 1_000L
        const val NOT_ANSWERED_TEXT =
            "Não consegui responder a isto com os dados dos seus clientes e a legislação de referência. Reformule a pergunta ou abra a empresa em causa."
    }
}
