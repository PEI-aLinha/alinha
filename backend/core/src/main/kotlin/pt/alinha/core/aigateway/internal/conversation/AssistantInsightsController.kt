package pt.alinha.core.aigateway.internal.conversation

import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import pt.alinha.core.access.Permissions
import pt.alinha.core.access.RequiresPermission
import pt.alinha.core.aigateway.ActiveHandoff
import pt.alinha.core.aigateway.ActiveHandoffLookup
import pt.alinha.core.aigateway.AiGateway
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.PolicyAnswer
import pt.alinha.core.aigateway.PolicyType
import pt.alinha.core.aigateway.SourceExcerpt
import pt.alinha.core.aigateway.UnknownSourceException
import pt.alinha.core.tenant.TenantAgnostic
import java.security.Principal
import java.util.UUID

data class FeedbackRequest(val rating: String? = null, val reason: String? = null)

data class PolicyAnswerRequest(val questionId: String? = null, val answer: String? = null)

data class PolicyDraftRequest(val policyType: String? = null, val answers: List<PolicyAnswerRequest>? = null)

/** A policy type as the page lists it (`contracts/assistant/policies.v1.yaml`). */
data class PolicyTypeView(val id: String, val title: String, val description: String, val legislation: List<String>, val questions: List<PolicyQuestionView>) {
    companion object {
        fun of(policy: PolicyType) = PolicyTypeView(
            policy.id, policy.title, policy.description, policy.legislation,
            policy.questions.map { PolicyQuestionView(it.id, it.label) },
        )
    }
}

data class PolicyQuestionView(val id: String, val label: String)

/**
 * The assistant's wave 2 endpoints, under `/api/assistant`: ratings of its replies, the text of the legislation it
 * cites, the consultant's inbox of handed-off conversations and the guided policy drafts. The caller is the token's
 * `sub` and the organization comes from the token (TenantContext), never from the request; the one exception is the
 * inbox, which spans the organizations of the consultant's token (ADR 0010).
 */
@RestController
@RequestMapping("/api/assistant")
class AssistantInsightsController(
    private val conversations: Conversations,
    private val permissions: Permissions,
    private val gateway: AiGateway,
    private val inbox: HandoffInbox,
    private val activeHandoff: ActiveHandoffLookup,
    private val policies: PolicyCatalogue,
) {
    @RequiresPermission("conversation", "write")
    @PutMapping("/conversations/{id}/messages/{messageId}/feedback")
    fun rate(principal: Principal, @PathVariable id: UUID, @PathVariable messageId: UUID, @RequestBody request: FeedbackRequest): MessageView {
        val rating = FeedbackRating.of(request.rating)
            ?: throw InvalidConversationInputException("rating", "Indique se a resposta ajudou ou não.")
        val reason = request.reason?.let {
            FeedbackReason.of(it) ?: throw InvalidConversationInputException("reason", "O motivo indicado não é válido.")
        }
        if (reason != null && rating != FeedbackRating.DOWN) {
            throw InvalidConversationInputException("reason", "O motivo só se indica quando a resposta não ajudou.")
        }
        return conversations.rate(caller(principal), id, messageId, rating, reason)
    }

    @RequiresPermission("conversation", "review")
    @GetMapping("/feedback/summary")
    fun feedbackSummary(): AssistantFeedbackSummary = conversations.feedbackSummary()

    /** The AI Service is called only through the gateway (RNF11); a reference it does not list is a 404. */
    @RequiresPermission("assistant", "ask")
    @GetMapping("/sources")
    fun source(@RequestParam reference: String): SourceExcerpt = try {
        gateway.excerpt(reference.trim())
    } catch (_: UnknownSourceException) {
        throw SourceNotFoundException()
    } catch (_: AiServiceUnavailableException) {
        throw AssistantUpstreamException()
    }

    /** Tenant-agnostic (ADR 0010): the organizations are those of the consultant's token, never the request's. */
    @TenantAgnostic
    @RequiresPermission("conversation", "review")
    @GetMapping("/handoffs")
    fun handoffs(): List<HandoffInboxItem> = inbox.waiting()

    /**
     * The conversation of the token's organization (or the one picked with `X-Alinha-Tenant`) that is waiting for the
     * consultant: ids and reason only, 204 when there is none. A read, so no audit.
     */
    @RequiresPermission("conversation", "review")
    @GetMapping("/conversations/active-handoff")
    fun activeHandoff(): ResponseEntity<ActiveHandoff> =
        activeHandoff.current()?.let { ResponseEntity.ok(it) } ?: ResponseEntity.noContent().build()

    @RequiresPermission("assistant", "ask")
    @GetMapping("/policies")
    fun policies(): List<PolicyTypeView> = policies.all().map(PolicyTypeView::of)

    @RequiresPermission("conversation", "write")
    @PostMapping("/conversations/{id}/policy-draft")
    fun draftPolicy(principal: Principal, @PathVariable id: UUID, @RequestBody request: PolicyDraftRequest): ConversationView {
        val policy = request.policyType?.let(policies::find)
            ?: throw InvalidConversationInputException("policyType", "Escolha uma das políticas disponíveis.")
        return conversations.draftPolicy(caller(principal), id, policy, validAnswers(policy, request.answers))
    }

    /**
     * The answers the person gave, each to a question of [policy] and once, at most [PolicyCatalogue.maxAnswerLength]
     * characters. A blank answer is left out: the draft leaves a placeholder for what the answers do not say. At least
     * one is needed. Nothing is read from the answers but their text: they are untrusted data.
     */
    private fun validAnswers(policy: PolicyType, given: List<PolicyAnswerRequest>?): List<PolicyAnswer> {
        val known = policy.questions.map { it.id }.toSet()
        if (given.isNullOrEmpty() || given.size > known.size) {
            throw InvalidConversationInputException("answers", "Responda a pelo menos uma pergunta.")
        }
        val seen = mutableSetOf<String>()
        val answers = given.mapNotNull { item ->
            val questionId = item.questionId.orEmpty()
            if (questionId !in known || !seen.add(questionId)) {
                throw InvalidConversationInputException("answers", "Há uma pergunta que não faz parte desta política.")
            }
            val answer = item.answer?.trim().orEmpty()
            if (answer.length > policies.maxAnswerLength) {
                throw InvalidConversationInputException("answers", "Cada resposta pode ter até ${policies.maxAnswerLength} caracteres.")
            }
            answer.takeIf { it.isNotEmpty() }?.let { PolicyAnswer(questionId, it) }
        }
        if (answers.isEmpty()) throw InvalidConversationInputException("answers", "Responda a pelo menos uma pergunta.")
        return answers
    }

    private fun caller(principal: Principal) = Caller(principal.name, permissions.has("conversation", "review"))
}
