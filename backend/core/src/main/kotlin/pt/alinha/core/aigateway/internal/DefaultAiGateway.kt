package pt.alinha.core.aigateway.internal

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager
import pt.alinha.core.aigateway.AssistantEntity
import pt.alinha.core.aigateway.ProposedAction
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiGateway
import pt.alinha.core.aigateway.AiPolicyRequest
import pt.alinha.core.aigateway.AiRiskScenarioRequest
import pt.alinha.core.aigateway.SourceExcerpt
import pt.alinha.core.aigateway.UnknownSourceException
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AiRequest
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.AiServiceUnavailableException.Companion.TENANT_RATE_LIMITED
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/**
 * Steps 4-5 and 8 of the AI request flow (#33): context for the current tenant only, redaction (RNF13), the contract's
 * limits, the call, then the output checks; and the draft's provenance in the Audit Trail (RNF14). Client content is
 * only ever sent under `context.untrusted`, and the task (which picks the AI Service's prompt) comes from [AiTask],
 * never from client text (prompt injection).
 */
@Component
class DefaultAiGateway(
    private val tenants: TenantContext,
    private val contextBuilder: AiContextBuilder,
    private val questionContextBuilder: QuestionContextBuilder,
    private val redactor: Redactor,
    private val validator: AiContractValidator,
    private val client: AiServiceClient,
    private val checks: AiOutputChecks,
    private val audit: AuditTrail,
    private val requests: AiRequestRepository,
    private val properties: AiServiceProperties,
    /** Validates what the AI proposes (ADR 0019); without it a question's proposals are all dropped. */
    private val assistantActions: AssistantActions? = null,
    /** The references the knowledge base lists: an excerpt is looked up only for one of them. */
    private val knownSources: KnownSources? = null,
) : AiGateway {
    private val json = JsonMapper.builder().build()

    /** [recordProvenance] accepts only these, for the same tenant (alinha#237). */
    private val issued = IssuedDrafts()

    /** One organization's 429 pauses only that organization (#318). */
    internal val backoff = TenantBackoff()

    override fun draft(request: AiRequest): AiDraft {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "call AiGateway.draft() outside a transaction: it holds the database connection while the LLM runs"
        }
        val draft = send(prepare(request), tenants.current())
        markIssued(draft)
        return draft
    }

    /**
     * MANDATORY: queued only if the caller's write commits. Only the redacted body is stored (RNF13); the retrier
     * sends it later through [send], so the AI Service is still only called from here (RNF11).
     *
     * Asking again while a request for the same plugin, entity and task is open keeps its id. A different body
     * replaces the stored one (and takes a running request back to pending), audited like the first; the same body
     * writes nothing. If the open request ends between the conflicting insert and the lookup, the insert is tried
     * once more.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun requestDraft(request: AiRequest, requestedBy: String, entityType: String, entityId: String): UUID {
        require(PLUGIN_ID.matches(requestedBy)) { "requestedBy must be a plugin id" }
        require(entityType.isNotBlank() && entityId.isNotBlank()) { "entityType and entityId must not be blank" }
        val new = NewAiRequest(
            id = UUID.randomUUID(),
            tenantId = tenants.current().value,
            task = request.task.wireName,
            requestedBy = requestedBy,
            entityType = entityType,
            entityId = entityId,
            body = json.writeValueAsString(prepare(request)),
            maxAttempts = properties.retry.maxAttempts,
        )
        repeat(INSERT_TRIES) {
            requests.insert(new)?.let { id ->
                auditRequested(id, new)
                return id
            }
            requests.replaceOpenBody(new)?.let { id ->
                auditRequested(id, new)
                return id
            }
            requests.findOpenId(new)?.let { return it }
        }
        throw IllegalStateException("an open AI request kept conflicting but was never found")
    }

    private fun auditRequested(id: UUID, request: NewAiRequest) {
        audit.record(
            DRAFT_REQUESTED,
            AI_REQUEST,
            id.toString(),
            mapOf(
                "task" to request.task,
                "requestedBy" to request.requestedBy,
                "entityType" to request.entityType,
                "entityId" to request.entityId,
            ),
        )
    }

    /**
     * Context for the current tenant only, the contract's limits, redaction (RNF13) and the request schema: the body
     * that may leave the core. No HTTP call. Up to [MAX_DRAFT_ACTIONS] actions: [send] splits them into batches the
     * AI Service takes.
     */
    internal fun prepare(request: AiRequest): Map<String, Any?> {
        require(request.task != AiTask.POLICY) { "a policy draft is made with draftPolicy()" }
        require(request.task != AiTask.RISK_SCENARIO) { "a risk scenario is made with draftRiskScenario()" }
        val context = contextBuilder.build(request)
        require((context["gaps"] as? List<*>).orEmpty().isNotEmpty()) { "nothing to draft: the evaluation has no gaps" }
        // The limits on context.actions, for the whole draft: refused here, before any call or queueing.
        actionIdsOf(context, MAX_DRAFT_ACTIONS)

        return checked(request.task, context, request.personalData)
    }

    override fun ask(request: AiQuestionRequest): AiDraft {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "call AiGateway.ask() outside a transaction: it holds the database connection while the LLM runs"
        }

        val body = questionBody(request)
        // Checked like a draft, so recordProvenance accepts it too: a caller that stores the answer can audit it.
        val draft = send(body, tenants.current())
        markIssued(draft)
        return draft
    }

    /** The checked and redacted body of a question: what may leave the core. */
    private fun questionBody(request: AiQuestionRequest, withReferences: Boolean = false): Map<String, Any?> = try {
        checked(AiTask.QUESTION, questionContextBuilder.build(request, withReferences), request.personalData)
    } catch (refused: IllegalArgumentException) {
        // The gateway's own refusal (the contract's limits): typed, so the caller does not mistake an unrelated
        // IllegalArgumentException from elsewhere for an answer it cannot give.
        throw InvalidAiRequestException(refused.message ?: "invalid AI request")
    }

    /**
     * [ask]'s context, for the tool loop to send with each step (ADR 0023), which also offers the operations on records
     * the tools look up.
     */
    internal fun questionContext(request: AiQuestionRequest): Map<String, Any?> =
        (questionBody(request, withReferences = true)["context"] as Map<*, *>).entries.associate { (key, value) -> key as String to value }

    /** Whether [body] is inside the AI Service's limits on a request. */
    internal fun fits(body: Map<String, Any?>): Boolean =
        depth(body["context"]) <= MAX_CONTEXT_DEPTH && json.writeValueAsBytes(body).size <= MAX_BODY_BYTES

    /**
     * One step of the tool loop: the request checked like a draft's, the tenant's pause after a 429, and the answer
     * checked against the contract. Never in a transaction.
     *
     * @throws AiDraftRejectedException when the answer is not an `AgentStep`.
     */
    internal fun agentTurn(body: Map<String, Any?>, tenant: TenantId): Map<String, Any?> {
        try {
            requireWithinLimits(body)
            validator.validate("AgentTurnRequest", body)
        } catch (refused: IllegalArgumentException) {
            throw InvalidAiRequestException(refused.message ?: "invalid AI request")
        }
        val answer = paced(tenant) { client.createAgentTurn(body) }
        try {
            validator.validate("AgentStep", answer)
        } catch (_: IllegalArgumentException) {
            val said = answer["draft"] as? Map<*, *> ?: answer
            throw AiDraftRejectedException(
                AiDraftRejection.INVALID_FORMAT, said["model"] as? String, said["promptVersion"] as? String,
            )
        }
        return answer
    }

    /**
     * The tool loop's final draft, checked as [ask]'s; [sections] are the organization sections it may cite and
     * [entities] the records its tools returned, the only ones a proposal may change. [recorded] are the proposals the
     * model made through its `propose_*` tools, already checked: when not null they are the cards, and any `<action>` tag
     * in the text is ignored.
     */
    internal fun checkAnswer(
        answer: Map<String, Any?>,
        context: Map<String, Any?>,
        sections: Map<String, String>,
        entities: List<AssistantEntity>,
        recorded: List<ProposedAction>? = null,
        /** False for the portfolio assistant (ADR 0028): it has no tenant, and its answers have no provenance to record. */
        issueToTenant: Boolean = true,
    ): AiDraft {
        val draft = checkedQuestion(answer, context, sections, entities, recorded)
        if (issueToTenant) markIssued(draft)
        return draft
    }

    private fun checkedQuestion(
        answer: Map<String, Any?>,
        context: Map<*, *>,
        sections: Map<String, String>,
        entities: List<AssistantEntity> = emptyList(),
        recorded: List<ProposedAction>? = null,
    ): AiDraft {
        val draft = checks.check(answer, null, AiTask.QUESTION.ranked, allowNotAnswered = true, organizationSections = sections)
        if (recorded != null) {
            val cards = recorded.take(AssistantActions.MAX_PROPOSALS)
            return if (cards.isEmpty()) draft else draft.copy(proposedActions = cards)
        }
        return withProposals(draft, answer, context, entities)
    }

    /**
     * The AI Service's proposals are never trusted: each is checked again against what this request offered and what
     * the caller may do (ADR 0019).
     */
    private fun withProposals(
        draft: AiDraft,
        answer: Map<String, Any?>,
        context: Map<*, *>,
        entities: List<AssistantEntity>,
    ): AiDraft {
        val proposed = assistantActions?.validate(answer["proposedActions"], offeredActionIds(context), entities).orEmpty()
        return if (proposed.isEmpty()) draft else draft.copy(proposedActions = proposed)
    }

    /** Calls the AI Service unless [tenant] is waiting after a 429; a new 429 starts that wait. */
    private fun <T> paced(tenant: TenantId, call: () -> T): T {
        backoff.remaining(tenant)?.let { throw AiServiceUnavailableException(HTTP_TOO_MANY_REQUESTS, TENANT_RATE_LIMITED, it) }
        return try {
            call()
        } catch (e: AiServiceUnavailableException) {
            if (e.status == HTTP_TOO_MANY_REQUESTS) {
                throw AiServiceUnavailableException(e.status, e.code, backoff.limited(tenant, e.retryAfter))
            }
            throw e
        }
    }

    override fun draftPolicy(request: AiPolicyRequest): AiDraft {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "call AiGateway.draftPolicy() outside a transaction: it holds the database connection while the LLM runs"
        }
        val body = try {
            checked(AiTask.POLICY, policyContext(request), request.personalData)
        } catch (refused: IllegalArgumentException) {
            throw InvalidAiRequestException(refused.message ?: "invalid AI request")
        }
        val draft = send(body, tenants.current())
        markIssued(draft)
        return draft
    }

    /**
     * `context.policy` is the core's catalogue entry (trusted); the person's answers go under `untrusted`, the only
     * place client text may be (prompt injection), and are redacted with the rest of the context (RNF13).
     */
    private fun policyContext(request: AiPolicyRequest): Map<String, Any?> = mapOf(
        "policy" to mapOf(
            "id" to request.policy.id,
            "title" to request.policy.title,
            "legislation" to request.policy.legislation,
            "questions" to request.policy.questions.map { mapOf("id" to it.id, "label" to it.label) },
        ),
        "untrusted" to mapOf(
            "policy" to mapOf("answers" to request.answers.map { mapOf("questionId" to it.questionId, "answer" to it.answer) }),
        ),
    )

    override fun draftRiskScenario(request: AiRiskScenarioRequest): AiDraft {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "call AiGateway.draftRiskScenario() outside a transaction: it holds the database connection while the LLM runs"
        }
        val body = try {
            checked(AiTask.RISK_SCENARIO, riskScenarioContext(request), request.personalData)
        } catch (refused: IllegalArgumentException) {
            throw InvalidAiRequestException(refused.message ?: "invalid AI request")
        }
        val draft = send(body, tenants.current())
        markIssued(draft)
        return draft
    }

    /**
     * The risk is what people wrote in the register, so it travels under `untrusted` and is redacted with the rest of the
     * context (RNF13); only fields that are set are sent. The profile is codes, never the organization's name.
     */
    private fun riskScenarioContext(request: AiRiskScenarioRequest): Map<String, Any?> {
        val risk = linkedMapOf<String, Any?>("threat" to request.threat)
        listOf(
            "vulnerability" to request.vulnerability, "description" to request.description,
            "assetName" to request.assetName, "assetType" to request.assetType,
            "assetCriticality" to request.assetCriticality, "likelihood" to request.likelihood, "impact" to request.impact,
        ).forEach { (key, value) -> if (value != null) risk[key] = value }
        val profile = listOf("sector" to request.sector, "subsector" to request.subsector, "sizeClass" to request.sizeClass)
            .filter { it.second != null }.toMap()
        return mapOf("untrusted" to buildMap {
            put("risk", risk)
            if (profile.isNotEmpty()) put("organizationProfile", profile)
        })
    }

    override fun excerpt(reference: String): SourceExcerpt {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "call AiGateway.excerpt() outside a transaction: it holds the database connection while the AI Service answers"
        }
        if (reference.isBlank() || reference.length > MAX_REFERENCE_CHARS || knownSources?.contains(reference) != true) {
            throw UnknownSourceException()
        }
        backoff.remaining(tenants.current())?.let {
            throw AiServiceUnavailableException(HTTP_TOO_MANY_REQUESTS, TENANT_RATE_LIMITED, it)
        }
        val text = client.getExcerpt(reference) ?: throw UnknownSourceException()
        return SourceExcerpt(reference, text.take(MAX_EXCERPT_CHARS))
    }

    /** Limits, redaction, the contract's check of the request, the call, and the output checks. */
    private fun checked(
        task: AiTask,
        context: Map<String, Any?>,
        personalData: Set<String>,
    ): Map<String, Any?> {
        // Limits first, on the raw context: redacting text that will be refused anyway is wasted work.
        requireWithinLimits(mapOf("task" to task.wireName, "context" to context))
        val body = mapOf("task" to task.wireName, "context" to redacted(task, context, personalData))
        requireWithinLimits(body) // placeholders can be longer than what they replace
        // The contract is per request: a draft over more actions than one takes is checked as send() sends it.
        val requests = if (task.sendsActions) batchesOf(body) else listOf(body)
        requests.forEach { validator.validate("DraftRequest", it) }
        return body
    }

    /**
     * Sends a body made by [prepare] for [tenant] and checks the answer. Never in a transaction. While [tenant] waits
     * after a 429 the service is not called ([AiServiceUnavailableException.TENANT_RATE_LIMITED]); a new 429 starts the
     * wait the service asked for.
     *
     * A structured task (roadmap, explanation) over more than [ACTIONS_PER_BATCH] actions is split by [batchesOf]: the
     * batches are sent at the same time, each answer is checked against its own actions, and the drafts are [merged]
     * in batch order. The draft fails if any batch fails, with the exception of the first failed batch in batch order,
     * once every batch has ended: never a partial draft. A body queued before batching is batched here too.
     *
     * @throws InvalidAiRequestException when [body] is not one [prepare] makes now (an unknown task, or a request
     *   queued before `context.actions` existed): it would never succeed, so it is not sent.
     */
    internal fun send(body: Map<String, Any?>, tenant: TenantId): AiDraft {
        val task = AiTask.entries.firstOrNull { it.wireName == body["task"] }
            ?: throw InvalidAiRequestException("AI request with an unknown task")
        val context = body["context"] as? Map<*, *> ?: throw InvalidAiRequestException("AI request without a context")
        // Only a structured task sends actions; a question is free text and has none.
        val actionIds = if (task.sendsActions) actionIdsOf(context, MAX_DRAFT_ACTIONS) else null
        val batches = if (actionIds == null) listOf(body) else batchesOf(body)
        if (batches.size > 1) return merged(sentInBatches(batches, task, tenant), task.ranked)
        val answer = paced(tenant) { client.createDraft(body) }
        if (task == AiTask.QUESTION) return checkedQuestion(answer, context, organizationSectionsOf(context))
        if (task == AiTask.RISK_SCENARIO) return checks.checkRiskScenario(answer)
        return checks.check(
            answer,
            actionIds,
            task.ranked,
            allowNotAnswered = false,
            organizationSections = organizationSectionsOf(context),
        )
    }

    /**
     * Every batch sent at the same time, one virtual thread each, so the whole draft takes about as long as its slowest
     * batch, within one read timeout. Returns once every batch has ended; the checked drafts in batch order.
     */
    private fun sentInBatches(batches: List<Map<String, Any?>>, task: AiTask, tenant: TenantId): List<AiDraft> {
        val futures = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            batches.map { batch -> executor.submit(Callable { sentBatch(batch, task, tenant) }) }
        } // close() waits for every batch
        val results = futures.map { future ->
            try {
                Result.success(future.get())
            } catch (failed: ExecutionException) {
                Result.failure(failed.cause ?: failed)
            }
        }
        // The first failed batch's exception is the one thrown; the later ones ride along as suppressed, so a mixed
        // failure (a 504 here, a rejected answer there) stays visible on the exception that is thrown.
        val failures = results.mapNotNull { it.exceptionOrNull() }
        if (failures.isNotEmpty()) {
            throw failures.first().also { first -> failures.drop(1).forEach { if (it !== first) first.addSuppressed(it) } }
        }
        return results.map { it.getOrThrow() }
    }

    private fun sentBatch(batch: Map<String, Any?>, task: AiTask, tenant: TenantId): AiDraft {
        val context = batch["context"] as Map<*, *>
        val actionIds = actionIdsOf(context)
        val answer = paced(tenant) { client.createDraft(batch) }
        return checks.check(
            answer,
            actionIds,
            task.ranked,
            allowNotAnswered = false,
            organizationSections = organizationSectionsOf(context),
        )
    }

    /**
     * [context] redacted (RNF13), except the question's action catalogue: it is the core's own text, and its params are
     * declared as `{"name": ...}`, which redaction reads as a person's name. The AI then could not fill any of them in,
     * and every proposal with a required param was dropped.
     */
    private fun redacted(task: AiTask, context: Map<String, Any?>, personalData: Set<String>): Map<String, Any?> {
        val safe = redactor.redact(context, personalData)
        val actions = (context["assistant"] as? Map<*, *>)?.get("actions")
        val assistant = safe["assistant"] as? Map<*, *>
        if (task != AiTask.QUESTION || actions == null || assistant == null) return safe
        return safe + ("assistant" to assistant + ("actions" to actions))
    }

    /** The ids of `context.assistant.actions`; null when the request offered no actions (the chat is the only one that does). */
    private fun offeredActionIds(context: Map<*, *>): List<String>? {
        val assistant = context["assistant"] as? Map<*, *> ?: return null
        return (assistant["actions"] as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.get("id") as? String }
    }

    /** Lets [recordProvenance] accept [draft] in the current tenant: only for a draft the gateway checked. */
    internal fun markIssued(draft: AiDraft) {
        issued.add(draft, tenants.current())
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
            "provenance is recorded only for a draft AiGateway.draft() or ask() returned to the current tenant"
        }
        audit.record(DRAFT_CREATED, entityType, entityId, mapOf("task" to task.wireName), draft.provenance())
    }

    companion object {
        private const val HTTP_TOO_MANY_REQUESTS = 429
        const val DRAFT_CREATED = "ai.draft.created"
        const val DRAFT_REQUESTED = "ai.draft.requested"
        const val DRAFT_FAILED = "ai.draft.failed"
        const val AI_REQUEST = "ai-request"

        /** The contract's `GET /v1/excerpts` `reference` maxLength. */
        const val MAX_REFERENCE_CHARS = 200

        /** One article is a few thousand characters; the cap keeps a misbehaving service from filling a response. */
        const val MAX_EXCERPT_CHARS = 20_000
        private val PLUGIN_ID = Regex("^[a-z][a-z0-9-]*$")

        /** The first insert, and one more when the open request it conflicted with ended in between. */
        private const val INSERT_TRIES = 2
        /** contracts/ai/ai-service.v1.yaml: `context` nests at most 20 objects/arrays (the AI Service answers 422). */
        const val MAX_CONTEXT_DEPTH = 20
        /** The AI Service's MAX_REQUEST_BYTES default, 256 KiB (it answers 413). */
        const val MAX_BODY_BYTES = 256 * 1024
    }
}

/** A structured task (roadmap, explanation): its context carries `actions`, which the answer's items follow. */
private val AiTask.sendsActions: Boolean get() = this != AiTask.QUESTION && this != AiTask.POLICY && this != AiTask.RISK_SCENARIO

/**
 * A request the gateway will not send: a stored body that is not one [DefaultAiGateway.prepare] makes now. The
 * retrier ends it at once instead of retrying it.
 */
internal class InvalidAiRequestException(message: String) : IllegalArgumentException(message)

/**
 * The AI Service's limits on `context.actions` in one request (ai_service/structured.py `actions_of`): beyond them it
 * answers 422. The gateway sends at most [ACTIONS_PER_BATCH] per request, and up to [MAX_DRAFT_ACTIONS] per draft.
 */
internal const val MAX_ACTIONS = 100
internal const val MAX_ACTION_ID_CHARS = 200

/**
 * The ids of `context.actions`: 1 to [limit] actions ([MAX_ACTIONS] for one request, [MAX_DRAFT_ACTIONS] for a whole
 * draft), each with a unique, non-blank string id of at most [MAX_ACTION_ID_CHARS] characters. Checked before anything
 * is sent or queued, as the AI Service checks it.
 *
 * @throws InvalidAiRequestException otherwise.
 */
internal fun actionIdsOf(context: Map<*, *>, limit: Int = MAX_ACTIONS): List<String> {
    val actions = context["actions"] as? List<*>
    if (actions.isNullOrEmpty()) throw InvalidAiRequestException("context.actions must be a non-empty list")
    if (actions.size > limit) throw InvalidAiRequestException("context.actions has more than $limit actions")
    val ids = actions.map {
        ((it as? Map<*, *>)?.get("id") as? String)?.takeIf(String::isNotBlank)
            ?: throw InvalidAiRequestException("every action needs a non-blank string id")
    }
    if (ids.any { it.length > MAX_ACTION_ID_CHARS }) {
        throw InvalidAiRequestException("an action id has more than $MAX_ACTION_ID_CHARS characters")
    }
    if (ids.toSet().size != ids.size) throw InvalidAiRequestException("action ids must be unique")
    return ids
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
