package pt.alinha.core.aigateway.internal.conversation

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiGateway
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.internal.InvalidAiRequestException
import pt.alinha.core.audit.AuditTrail
import java.time.Instant
import java.util.UUID

/**
 * A draft reply for the consultant to edit and send (ADR 0024), labelled AI-generated: the answer of the question
 * path to the client's last question, with the exchanges before it and the organization's context, which for a
 * consultant includes the briefing. Nothing is stored or sent here: the consultant sends the text through the existing
 * reply or review flow. "AI drafts, humans decide" (RNF12).
 */
data class SuggestedReply(
    val text: String,
    val aiGenerated: Boolean,
    /** The legislation references the draft cites. */
    val sources: List<String>,
    /** The sections of the organization's own data the draft cites. */
    val organizationSources: List<OrganizationSourceView>,
    val generatedAt: Instant,
)

/** Reads the question and history ([Conversations.suggestionBasis]), asks the AI outside any transaction, audits the draft. */
@Service
class ReplySuggester(
    private val conversations: Conversations,
    private val ai: AiGateway,
    private val audit: AuditTrail,
    private val tx: TransactionOperations,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * @throws NothingToAnswerException when the client has asked nothing.
     * @throws SuggestionNotAvailableException when the AI has nothing grounded to suggest.
     * @throws AssistantUpstreamException when the AI Service cannot be reached.
     */
    fun suggest(caller: Caller, id: UUID): SuggestedReply {
        val basis = conversations.suggestionBasis(caller, id)
        val draft = try {
            ai.ask(AiQuestionRequest(basis.question, history = basis.history, includeOrganizationContext = true))
        } catch (rejected: AiDraftRejectedException) {
            log.info("Reply suggestion rejected ({})", rejected.reason)
            throw SuggestionNotAvailableException()
        } catch (_: AiServiceUnavailableException) {
            throw AssistantUpstreamException()
        } catch (refused: InvalidAiRequestException) {
            log.warn("Cannot build the reply suggestion's AI request: {}", refused.message)
            throw AssistantUpstreamException()
        }
        if (draft.notAnswered) throw SuggestionNotAvailableException()
        // Ids and the draft's provenance only (RNF14): never the question or the text.
        tx.executeWithoutResult {
            audit.record(REPLY_SUGGESTED, Conversations.ENTITY, id.toString(), emptyMap(), draft.provenance())
        }
        return SuggestedReply(
            text = draft.text,
            aiGenerated = true,
            sources = draft.sources,
            organizationSources = draft.organizationSources.map { OrganizationSourceView(it.id, it.label) },
            generatedAt = draft.generatedAt,
        )
    }

    companion object {
        const val REPLY_SUGGESTED = "assistant.reply-suggested"
    }
}
