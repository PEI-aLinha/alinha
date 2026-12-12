package pt.alinha.core.aigateway.internal.conversation.portfolio

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.AiTurn
import pt.alinha.core.aigateway.AiTurnRole
import pt.alinha.core.aigateway.internal.AgentResult
import pt.alinha.core.aigateway.internal.AiRejections
import pt.alinha.core.aigateway.internal.conversation.ConversationNotFoundException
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
                ),
            )
            conversation.nameAfter(text)
            conversation.touch(now)
            audit.record(
                owner, PortfolioAudit.MESSAGE_SENT, id,
                mapOf(
                    "messageId" to question.id.toString(), "replyId" to reply.id.toString(),
                    "steps" to answered?.steps, "tools" to answered?.tools.orEmpty(),
                    "rejected" to (answered?.rejected?.let { AiRejections.details(it) }),
                ),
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
