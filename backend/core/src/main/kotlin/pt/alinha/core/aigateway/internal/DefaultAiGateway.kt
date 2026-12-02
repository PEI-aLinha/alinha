package pt.alinha.core.aigateway.internal

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiGateway
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AiRequest
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.audit.AuditTrail
import tools.jackson.databind.json.JsonMapper

/**
 * Steps 4-5 and 8 of the AI request flow (#33): context for the current tenant only, redaction (RNF13), the contract's
 * limits, the call, then the output checks; and the draft's provenance in the Audit Trail (RNF14). Client content is
 * only ever sent under `context.untrusted`, and the task (which picks the AI Service's prompt) comes from [AiTask],
 * never from client text (prompt injection).
 */
@Component
class DefaultAiGateway(
    private val contextBuilder: AiContextBuilder,
    private val questionContextBuilder: QuestionContextBuilder,
    private val redactor: Redactor,
    private val validator: AiContractValidator,
    private val client: AiServiceClient,
    private val checks: AiOutputChecks,
    private val audit: AuditTrail,
) : AiGateway {
    private val json = JsonMapper.builder().build()

    override fun draft(request: AiRequest): AiDraft {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "call AiGateway.draft() outside a transaction: it holds the database connection while the LLM runs"
        }
        val context = contextBuilder.build(request)
        require((context["gaps"] as List<*>).isNotEmpty()) { "nothing to draft: the evaluation has no gaps" }

        return checked(request.task, context, request.personalData, allowNotAnswered = false)
    }

    override fun ask(request: AiQuestionRequest): AiDraft {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "call AiGateway.ask() outside a transaction: it holds the database connection while the LLM runs"
        }

        return checked(AiTask.QUESTION, questionContextBuilder.build(request), request.personalData, allowNotAnswered = true)
    }

    /** Limits, redaction, the contract's check of the request, the call, and the output checks. */
    private fun checked(
        task: AiTask,
        context: Map<String, Any?>,
        personalData: Set<String>,
        allowNotAnswered: Boolean,
    ): AiDraft {
        // Limits first, on the raw context: redacting text that will be refused anyway is wasted work.
        requireWithinLimits(mapOf("task" to task.wireName, "context" to context))
        val body = mapOf("task" to task.wireName, "context" to redactor.redact(context, personalData))
        requireWithinLimits(body) // placeholders can be longer than what they replace
        validator.validate("DraftRequest", body)

        return checks.check(client.createDraft(body), allowNotAnswered)
    }

    private fun requireWithinLimits(body: Map<String, Any?>) {
        require(depth(body["context"]) <= MAX_CONTEXT_DEPTH) { "context is nested more than $MAX_CONTEXT_DEPTH levels" }
        val size = json.writeValueAsBytes(body).size
        require(size <= MAX_BODY_BYTES) { "AI request is $size bytes, over the AI Service's limit of $MAX_BODY_BYTES" }
    }

    /** MANDATORY: the entry commits or rolls back with the write that stores the draft (RNF04). Never the text. */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun recordProvenance(draft: AiDraft, task: AiTask, entityType: String, entityId: String) {
        audit.record(DRAFT_CREATED, entityType, entityId, mapOf("task" to task.wireName), draft.provenance())
    }

    companion object {
        const val DRAFT_CREATED = "ai.draft.created"
        /** contracts/ai/ai-service.v1.yaml: `context` nests at most 20 objects/arrays (the AI Service answers 422). */
        const val MAX_CONTEXT_DEPTH = 20
        /** The AI Service's MAX_REQUEST_BYTES default, 256 KiB (it answers 413). */
        const val MAX_BODY_BYTES = 256 * 1024
    }
}

/** Nesting depth of maps and lists, counted like the AI Service's `_depth`: the context itself is level 1. */
internal fun depth(value: Any?): Int {
    var deepest = 0
    val stack = ArrayDeque(listOf(value to 1))
    while (stack.isNotEmpty()) {
        val (current, level) = stack.removeLast()
        val children = when (current) {
            is Map<*, *> -> current.values
            is List<*> -> current
            else -> continue
        }
        deepest = maxOf(deepest, level)
        children.forEach { stack.addLast(it to level + 1) }
    }
    return deepest
}
