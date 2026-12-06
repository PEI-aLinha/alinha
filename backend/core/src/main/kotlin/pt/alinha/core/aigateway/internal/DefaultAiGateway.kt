package pt.alinha.core.aigateway.internal

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiGateway
import pt.alinha.core.aigateway.AiRequest
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.tenant.TenantContext
import tools.jackson.databind.json.JsonMapper

/**
 * Steps 4-5 and 8 of the AI request flow (#33): context for the current tenant only, redaction (RNF13), the contract's
 * limits, the call ([AiServiceClient]), then the output checks, items included; and the draft's provenance in the
 * Audit Trail (RNF14). Client content is
 * only ever sent under `context.untrusted`, and the task (which picks the AI Service's prompt) comes from [AiTask],
 * never from client text (prompt injection).
 */
@Component
class DefaultAiGateway(
    private val tenants: TenantContext,
    private val contextBuilder: AiContextBuilder,
    private val redactor: Redactor,
    private val validator: AiContractValidator,
    private val client: AiServiceClient,
    private val checks: AiOutputChecks,
    private val audit: AuditTrail,
) : AiGateway {
    private val json = JsonMapper.builder().build()

    /** [recordProvenance] accepts only these, for the same tenant (alinha#237). */
    private val issued = IssuedDrafts()

    override fun draft(request: AiRequest): AiDraft {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "call AiGateway.draft() outside a transaction: it holds the database connection while the LLM runs"
        }
        val context = contextBuilder.build(request)
        val gaps = (context["actions"] as List<*>).size
        require(gaps > 0) { "nothing to draft: the evaluation has no gaps" }
        require(gaps <= MAX_ACTIONS) { "$gaps gaps, over the AI Service's limit of $MAX_ACTIONS: draft one level at a time" }

        // Limits first, on the raw context: redacting text that will be refused anyway is wasted work.
        requireWithinLimits(mapOf("task" to request.task.wireName, "context" to context))
        val body = mapOf("task" to request.task.wireName, "context" to redactor.redact(context, request.personalData))
        requireWithinLimits(body) // placeholders can be longer than what they replace
        validator.validate("DraftRequest", body)

        val tenant = tenants.current()
        @Suppress("UNCHECKED_CAST")
        val sent = ((body["context"] as Map<String, Any?>)["actions"] as List<Map<String, Any?>>).map { it["id"] as String }
        return checks.check(client.createDraft(body), request.task, sent).also { issued.add(it, tenant) }
    }

    private fun requireWithinLimits(body: Map<String, Any?>) {
        require(depth(body["context"]) <= MAX_CONTEXT_DEPTH) { "context is nested more than $MAX_CONTEXT_DEPTH levels" }
        val size = json.writeValueAsBytes(body).size
        require(size <= MAX_BODY_BYTES) { "AI request is $size bytes, over the AI Service's limit of $MAX_BODY_BYTES" }
    }

    /** MANDATORY: the entry commits or rolls back with the write that stores the draft (RNF04). Never the text. */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun recordProvenance(draft: AiDraft, task: AiTask, entityType: String, entityId: String) {
        require(issued.tenantOf(draft) == tenants.current()) {
            "provenance is recorded only for a draft AiGateway.draft() returned to the current tenant"
        }
        audit.record(DRAFT_CREATED, entityType, entityId, mapOf("task" to task.wireName), draft.provenance())
    }

    companion object {
        const val DRAFT_CREATED = "ai.draft.created"
        /** The AI Service's limit on `context.actions` (ai_service/structured.py): beyond it it answers 422. */
        const val MAX_ACTIONS = 100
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
