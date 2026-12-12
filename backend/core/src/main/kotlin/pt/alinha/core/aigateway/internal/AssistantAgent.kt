package pt.alinha.core.aigateway.internal

import org.slf4j.LoggerFactory
import org.springframework.security.authentication.AnonymousAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantParamType
import pt.alinha.core.aigateway.AssistantParamSpec
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantContextSection
import pt.alinha.core.aigateway.AssistantEntity
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.ProposedAction
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** What the tool loop did with a question. */
sealed interface AgentResult {
    /** Not used: answer with [pt.alinha.core.aigateway.AiGateway.ask]. [fallback]: the AI Service has no tools. */
    data class NotUsed(val fallback: Boolean) : AgentResult

    /**
     * The checked answer, or why it was refused. [steps] counts the model calls; [tools] are `name:status` only, never
     * arguments, results or text.
     */
    data class Answered(
        val draft: AiDraft?,
        val rejected: AiDraftRejectedException?,
        val steps: Int,
        val tools: List<String>,
    ) : AgentResult
}

/**
 * The tool loop of a chat question (ADR 0023). The AI Service is stateless: each step sends the same context and tools
 * with every earlier step, and gets either the calls to run or the final draft. The core runs the tools, on the request
 * thread with the caller's permissions, and bounds the turn: model calls, tool calls, time and bytes. Arguments, results
 * and the model's text are untrusted; the final draft passes the same checks as any answer.
 */
@Component
class AssistantAgent(
    private val gateway: DefaultAiGateway,
    private val registry: AssistantToolRegistry,
    private val actions: AssistantActions,
    private val tenants: TenantContext,
    private val permissions: Permissions,
    private val redactor: Redactor,
    private val transactions: PlatformTransactionManager,
    private val properties: AssistantAgentProperties,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val json = JsonMapper.builder().build()

    /** Whether the tool loop is switched on: without it nothing continues after a card. */
    val enabled: Boolean get() = properties.enabled

    /** Until then the AI Service is taken to have no tools, so no turn is spent finding out again. */
    @Volatile
    private var unsupportedUntil: Instant = Instant.MIN

    /**
     * Answers [request] with tools. Call it outside a transaction. [consulting] hears the progress text of each tool before it
     * runs. [known] are records the core itself vouches for (the one the person has just confirmed a card about, ADR 0023
     * amendment): a proposal may name them without a lookup, like the records a tool returned.
     * @throws AiServiceUnavailableException as [pt.alinha.core.aigateway.AiGateway.ask].
     */
    fun answer(request: AiQuestionRequest, known: List<AssistantEntity> = emptyList(), consulting: (String) -> Unit): AgentResult {
        if (!properties.enabled) return AgentResult.NotUsed(fallback = false)
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "call AssistantAgent.answer() outside a transaction: it holds the database connection while the LLM runs"
        }
        val deadline = clock.instant().plus(properties.deadline)
        val tenant = tenants.current()
        val caller = AssistantCaller(tenant, permissions, currentSubject())
        val offered = registry.offered(caller)
        if (offered.isEmpty()) return AgentResult.NotUsed(fallback = false)
        if (clock.instant().isBefore(unsupportedUntil)) return AgentResult.NotUsed(fallback = true)

        val turn = Turn(request, caller, tenant, offered, proposalToolsFor(offered), gateway.questionContext(request), consulting, known)
        return turn.run(deadline)
    }

    /** The token's `sub` of the request this turn runs in (as the audit actor); null without a signed-in person. */
    private fun currentSubject(): String? {
        val auth = SecurityContextHolder.getContext().authentication
        if (auth == null || auth is AnonymousAuthenticationToken || !auth.isAuthenticated) return null
        return (auth.principal as? Jwt)?.subject ?: auth.name
    }

    /**
     * The `propose_*` tools of the operations the caller may confirm, within the request's room for tools; one that would
     * take a read tool's name is left out. An operation without its tool cannot be proposed in this turn.
     */
    private fun proposalToolsFor(offered: List<RegisteredTool>): List<ProposalTool> {
        val all = actions.proposalTools().filter { registry.find(it.name) == null }
        val room = (AssistantToolRegistry.MAX_TOOLS - offered.size).coerceAtLeast(0)
        if (all.size > room) log.warn("{} assistant operations have no propose tool: a request carries at most {} tools", all.size - room, AssistantToolRegistry.MAX_TOOLS)
        return all.take(room)
    }

    /** One tool call's outcome, as it is sent back. */
    private data class CallResult(val sectionId: String, val label: String, val status: String, val facts: List<Map<String, String>>)

    /** What a tool returned: the facts the model reads and the records behind them, which stay in the core. */
    private data class Found(val facts: List<Map<String, String>>, val entities: List<AssistantEntity>)

    private data class Step(val calls: List<Map<*, *>>, val text: String?, val opaque: String?, val results: List<Map<String, Any?>>) {
        fun hasFacts() = results.any { (it["facts"] as List<*>).isNotEmpty() }

        fun withoutFacts() = copy(results = results.map { it + mapOf("status" to LIMIT, "facts" to emptyList<Any>()) })

        fun toBody(): Map<String, Any?> = buildMap {
            put("toolCalls", calls)
            put("results", results)
            text?.let { put("text", it) }
            opaque?.let { put("opaque", it) }
        }
    }

    /** The state of one question: never shared between requests. */
    private inner class Turn(
        private val request: AiQuestionRequest,
        private val caller: AssistantCaller,
        private val tenant: TenantId,
        private val offered: List<RegisteredTool>,
        private val proposers: List<ProposalTool>,
        private val context: Map<String, Any?>,
        private val consulting: (String) -> Unit,
        known: List<AssistantEntity>,
    ) {
        private val definitions = offered.map { it.definition() } + proposers.map { it.definition }
        private val proposerByName = proposers.associateBy { it.name }
        private val proposalSections = mutableSetOf<String>()
        /** The proposals the model made through its tools and the core accepted, one per operation and subject. */
        private val recorded = LinkedHashMap<Pair<String, Any>, ProposedAction>()
        private val contextSections = organizationSectionsOf(context)
        private val takenSections = contextSections.keys.toMutableSet()
        private val cache = HashMap<Pair<String, Map<String, Any?>>, CallResult>()
        private val trace = mutableListOf<String>()
        private val entities = LinkedHashSet<AssistantEntity>(known)
        private var past: List<Step> = emptyList()
        private var toolRuns = 0
        private var factBytes = 0

        /** Set when the turn must end with the next call: out of room for more results. */
        private var mustAnswer = false

        fun run(deadline: Instant): AgentResult {
            var modelCalls = 0
            while (true) {
                val remaining = Duration.between(clock.instant(), deadline)
                // No answer in time is no answer: the same failure as a call that times out.
                if (remaining.isNegative || remaining.isZero) {
                    throw AiServiceUnavailableException(null, AiServiceUnavailableException.UNREACHABLE)
                }
                if (modelCalls + 1 >= properties.maxSteps || remaining < FINAL_ONLY_UNDER) mustAnswer = true
                val body = fittingBody(remaining)
                // The context nearly fills a request on its own: the tools do not fit beside it.
                if (modelCalls == 0 && !gateway.fits(body)) return AgentResult.NotUsed(fallback = false)
                val finalOnly = mustAnswer
                modelCalls++
                val step = try {
                    gateway.agentTurn(body, tenant)
                } catch (rejected: AiDraftRejectedException) {
                    return answered(null, rejected, modelCalls)
                } catch (unavailable: AiServiceUnavailableException) {
                    if (modelCalls == 1 && hasNoTools(unavailable)) {
                        unsupportedUntil = clock.instant().plus(UNSUPPORTED_FOR)
                        return AgentResult.NotUsed(fallback = true)
                    }
                    throw unavailable
                }
                if (step["kind"] == FINAL) return finalAnswer(step["draft"] as Map<*, *>, modelCalls)
                val calls = (step["toolCalls"] as List<*>).map { it as Map<*, *> }
                // Told to answer and asked again, or two calls with one id: nothing the AI Service sends.
                if (finalOnly || calls.map { it["id"] }.toSet().size != calls.size) {
                    return answered(null, malformed(step), modelCalls)
                }
                val results = calls.mapIndexed { index, call -> resultOf(index, call) }
                past = past + Step(calls, step["text"] as String?, step["opaque"] as String?, results)
            }
        }

        private fun finalAnswer(draft: Map<*, *>, modelCalls: Int): AgentResult {
            // A proposal's result is the core's note to the model, not a fact about the company: it is never cited.
            val toolSections = past.flatMap { it.results }
                .filter { it["sectionId"] !in proposalSections }
                .associate { it["sectionId"] as String to it["label"] as String }
            @Suppress("UNCHECKED_CAST")
            val body = draft as Map<String, Any?>
            return try {
                answered(gateway.checkAnswer(
                        body, context, contextSections + toolSections, entities.toList(),
                        // Without propose tools the model has only the tags of its text.
                        recorded = if (proposers.isEmpty()) null else recorded.values.toList(),
                    ), null, modelCalls)
            } catch (rejected: AiDraftRejectedException) {
                answered(null, rejected, modelCalls)
            }
        }

        private fun answered(draft: AiDraft?, rejected: AiDraftRejectedException?, modelCalls: Int) =
            AgentResult.Answered(draft, rejected, modelCalls, trace.toList())

        private fun malformed(step: Map<String, Any?>) = AiDraftRejectedException(
            AiDraftRejection.INVALID_FORMAT, step["model"] as? String, step["promptVersion"] as? String,
        )

        /** The next request. Past 256 KiB the newest results go, then the newest steps, and the model must answer. */
        private fun fittingBody(remaining: Duration): Map<String, Any?> {
            var body = bodyFor(remaining)
            while (past.isNotEmpty() && !gateway.fits(body)) {
                mustAnswer = true
                val last = past.last()
                past = if (last.hasFacts()) past.dropLast(1) + last.withoutFacts() else past.dropLast(1)
                body = bodyFor(remaining)
            }
            return body
        }

        private fun bodyFor(remaining: Duration): Map<String, Any?> = mapOf(
            "task" to "question",
            "context" to context,
            "tools" to definitions,
            "steps" to past.map { it.toBody() },
            "finalOnly" to mustAnswer,
            // The AI Service gives up before the turn does, leaving time to check and store the answer.
            "timeoutSeconds" to (remaining.seconds - ANSWER_MARGIN_SECONDS).coerceIn(MIN_TIMEOUT_SECONDS, MAX_TURN_TIMEOUT_SECONDS).toInt(),
        )

        private fun resultOf(index: Int, call: Map<*, *>): Map<String, Any?> {
            val name = call["name"] as String
            val result = outcomeOf(index, name, call["arguments"] as Map<*, *>)
            // Only a registered name is kept: any other is the model's own text.
            val known = registry.find(name) != null || name in proposerByName
            trace += "${if (known) name else UNKNOWN}:${result.status}"
            // The core's own short note: it never counts against the budget of what tools returned.
            val facts = if (result.sectionId in proposalSections) result.facts else withinBudget(result.facts)
            val status = if (result.facts.isNotEmpty() && facts.isEmpty()) LIMIT else result.status
            return mapOf(
                "callId" to call["id"] as String,
                "sectionId" to result.sectionId,
                "label" to result.label,
                "status" to status,
                "facts" to facts,
            )
        }

        private fun outcomeOf(index: Int, name: String, arguments: Map<*, *>): CallResult {
            proposerByName[name]?.let { return proposalOutcome(index, it, arguments) }
            val tool = offered.firstOrNull { it.spec.name == name } ?: return refused(registry.find(name), DENIED)
            if (index >= properties.maxCallsPerStep) return refused(tool, LIMIT)
            // Checked again as it runs: offering a tool is not the permission to run it.
            if (!caller.can(tool.spec.permission.resource, tool.spec.permission.action)) return refused(tool, DENIED)
            val args = argumentsOf(tool, arguments) ?: return refused(tool, INVALID)
            cache[name to args]?.let { return it }
            if (toolRuns >= properties.maxCallsPerTurn) return refused(tool, LIMIT)
            toolRuns++
            return execute(tool, args).also { cache[name to args] = it }
        }

        /**
         * A `propose_*` call, handled here and never by plugin code: the core validates it like a proposal in the text.
         * It counts towards the limits of the turn. A valid one is kept for the final answer's cards; an invalid one is
         * answered with the reason, so the model can correct it.
         */
        private fun proposalOutcome(index: Int, tool: ProposalTool, arguments: Map<*, *>): CallResult {
            if (index >= properties.maxCallsPerStep) return proposed(LIMIT, null)
            val key = tool.name to arguments.entries.associate { it.key.toString() to it.value }
            cache[key]?.let { return it }
            if (toolRuns >= properties.maxCallsPerTurn) return proposed(LIMIT, null)
            toolRuns++
            consulting(PREPARING_PROPOSAL)
            return recordProposal(tool, arguments).also { cache[key] = it }
        }

        private fun recordProposal(tool: ProposalTool, arguments: Map<*, *>): CallResult =
            when (val check = actions.propose(tool.actionId, arguments, entities.toList())) {
                is ProposalCheck.Rejected -> proposed(if (check.denied) DENIED else INVALID, check.reason.takeUnless { check.denied })
                is ProposalCheck.Accepted -> {
                    val card = check.action
                    val key = card.actionId to (card.subject() ?: card.params)
                    if (key !in recorded && recorded.size >= AssistantActions.MAX_PROPOSALS) {
                        proposed(INVALID, "at most ${AssistantActions.MAX_PROPOSALS} proposals per answer: do not propose more")
                    } else {
                        // The same operation on the same subject again replaces the earlier proposal.
                        recorded[key] = card
                        proposed(OK, "proposal recorded; the person will confirm it on a card. Do not say it was done.")
                    }
                }
            }

        private fun proposed(status: String, note: String?): CallResult {
            val id = newSectionId(PROPOSAL_SECTION)
            proposalSections += id
            val facts = note?.let { listOf(mapOf("label" to PROPOSAL_NOTE, "value" to cut(it, OrganizationContextCollector.MAX_VALUE_CHARS))) }
            return CallResult(id, PROPOSAL_LABEL, status, facts.orEmpty())
        }

        private fun refused(tool: RegisteredTool?, status: String) = CallResult(
            newSectionId(tool?.sectionId ?: UNKNOWN_SECTION), tool?.spec?.label ?: UNKNOWN_LABEL, status, emptyList(),
        )

        private fun newSectionId(base: String): String {
            var id = base
            var n = 2
            // A numbered id must not be another tool's own: its label would be read back as that tool's.
            while (id in takenSections || (id != base && registry.isSectionId(id))) id = "$base-${n++}"
            takenSections += id
            return id
        }

        /**
         * The declared params only, each checked; null when a required one is missing or any given one does not fit: a
         * filter silently left out would answer another question. Models write "nothing" as "" or "null" and numbers as
         * text, so those are read as what they mean.
         */
        private fun argumentsOf(tool: RegisteredTool, arguments: Map<*, *>): Map<String, Any?>? {
            val args = LinkedHashMap<String, Any?>()
            for (param in tool.spec.params) {
                val value = written(param, arguments[param.name])
                if (value == null) {
                    if (param.required) return null
                    continue
                }
                args[param.name] = AssistantParams.check(param, value) ?: return null
            }
            return args
        }

        private fun written(param: AssistantParamSpec, value: Any?): Any? = when {
            value !is String -> value
            value.isBlank() || value.trim().equals("null", ignoreCase = true) -> null
            param.type == AssistantParamType.INTEGER -> value.trim().toLongOrNull() ?: value
            else -> value
        }

        private fun execute(tool: RegisteredTool, args: Map<String, Any?>): CallResult {
            consulting(tool.spec.progress ?: "$CONSULTING_PREFIX${tool.spec.label}")
            val readOnly = TransactionTemplate(transactions).apply {
                isReadOnly = true
                timeout = TOOL_TIMEOUT_SECONDS
            }
            val found = try {
                readOnly.execute { tool.call(caller, args) }
                    .let { Found(factsOf(it?.facts.orEmpty()), it?.entities.orEmpty()) }
            } catch (error: Exception) {
                // Only the type: the message may carry the plugin's data.
                log.warn("Assistant tool {} failed ({})", tool.spec.name, error.javaClass.simpleName)
                return refused(tool, ERROR)
            }
            if (found.facts.isEmpty()) return refused(tool, NOT_FOUND)
            entities += found.entities.take(AssistantContextSection.MAX_FACTS).filter { it.id.isNotBlank() && it.label.isNotBlank() }
            return refused(tool, OK).copy(facts = found.facts)
        }

        /** Cut, redacted like the context (RNF13), and cut again: a placeholder can be longer than what it replaces. */
        private fun factsOf(facts: List<AssistantFact>): List<Map<String, String>> {
            val bounded = facts.take(AssistantContextSection.MAX_FACTS)
                .filter { it.label.isNotBlank() && it.value.isNotBlank() }
                // Roomy, so that what straddles the real limit is still recognised whole.
                .map { mapOf("label" to cut(it.label.trim(), BEFORE_REDACTION), "value" to cut(it.value.trim(), BEFORE_REDACTION)) }
            val redacted = redactor.redact(mapOf("facts" to bounded), request.personalData)["facts"] as List<*>
            return redacted.map { raw ->
                val fact = raw as Map<*, *>
                mapOf(
                    "label" to cut(fact["label"] as String, OrganizationContextCollector.MAX_LABEL_CHARS),
                    "value" to cut(fact["value"] as String, OrganizationContextCollector.MAX_VALUE_CHARS),
                )
            }
        }

        /** The facts that still fit in what the turn's results may take; past it the model must answer. */
        private fun withinBudget(facts: List<Map<String, String>>): List<Map<String, String>> {
            val kept = facts.takeWhile { fact ->
                val size = json.writeValueAsBytes(fact).size
                (factBytes + size <= MAX_TURN_FACT_BYTES).also { if (it) factBytes += size }
            }
            if (kept.size < facts.size) mustAnswer = true
            return kept
        }
    }

    /** The AI Service predates the path, or its provider cannot call tools. */
    private fun hasNoTools(error: AiServiceUnavailableException) =
        error.status == HTTP_NOT_FOUND || (error.status == HTTP_UNPROCESSABLE && error.code == TOOLS_NOT_SUPPORTED)

    /** At most [max] characters, never ending on half of a surrogate pair. */
    private fun cut(text: String, max: Int): String = when {
        text.length <= max -> text
        Character.isHighSurrogate(text[max - 1]) -> text.substring(0, max - 1)
        else -> text.substring(0, max)
    }

    private companion object {
        const val CONSULTING_PREFIX = "A consultar: "
        const val PREPARING_PROPOSAL = "A preparar a proposta para si…"
        const val FINAL = "final"
        const val OK = "ok"
        const val DENIED = "denied"
        const val NOT_FOUND = "not_found"
        const val INVALID = "invalid"
        const val ERROR = "error"
        const val LIMIT = "limit"
        const val UNKNOWN = "unknown"
        const val UNKNOWN_SECTION = OrganizationContextCollector.SOURCE_PREFIX + UNKNOWN
        const val UNKNOWN_LABEL = "Dados da organização"
        const val PROPOSAL_SECTION = OrganizationContextCollector.SOURCE_PREFIX + "proposal"
        const val PROPOSAL_LABEL = "Proposta"
        const val PROPOSAL_NOTE = "Result"
        const val TOOLS_NOT_SUPPORTED = "tools_not_supported"
        const val HTTP_NOT_FOUND = 404
        const val HTTP_UNPROCESSABLE = 422
        const val TOOL_TIMEOUT_SECONDS = 5
        const val BEFORE_REDACTION = 2_000

        /** All the facts of a turn: with the context's 24 KiB of sections, well inside the 256 KiB of a request. */
        const val MAX_TURN_FACT_BYTES = 48 * 1024
        val FINAL_ONLY_UNDER: Duration = Duration.ofSeconds(30)
        val UNSUPPORTED_FOR: Duration = Duration.ofMinutes(5)
        const val ANSWER_MARGIN_SECONDS = 10
        /** The contract's shortest `timeoutSeconds`; the longest is [MAX_TURN_TIMEOUT_SECONDS]. */
        const val MIN_TIMEOUT_SECONDS = 5L
    }
}
