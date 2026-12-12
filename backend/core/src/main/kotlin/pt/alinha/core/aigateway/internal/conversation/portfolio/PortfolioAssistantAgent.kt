package pt.alinha.core.aigateway.internal.conversation.portfolio

import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.AiTurn
import pt.alinha.core.aigateway.AssistantContextSection
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.internal.AgentResult
import pt.alinha.core.aigateway.internal.AssistantAgentProperties
import pt.alinha.core.aigateway.internal.AssistantActions
import pt.alinha.core.aigateway.internal.AssistantParams
import pt.alinha.core.aigateway.internal.ProposalCheck
import pt.alinha.core.aigateway.internal.ProposalTool
import pt.alinha.core.aigateway.internal.subject
import pt.alinha.core.aigateway.AssistantEntity
import pt.alinha.core.aigateway.ProposedAction
import pt.alinha.core.aigateway.internal.DefaultAiGateway
import pt.alinha.core.aigateway.internal.MAX_TURN_TIMEOUT_SECONDS
import pt.alinha.core.aigateway.internal.OrganizationContextCollector
import pt.alinha.core.aigateway.internal.Redactor
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * The tool loop of the portfolio assistant (ADR 0028): [pt.alinha.core.aigateway.internal.AssistantAgent] without a
 * tenant. The context carries no organization data (the tools fetch it, one client at a time); each result becomes its own
 * `org:<tool>` section, labelled with the client it is about, so a citation never hides which client it came from. The
 * answer is checked like any other. It may propose operations for a client (ADR 0030): `propose_<id>` tools with the client
 * (`organization_id`) first, which the core checks like a read tool's; a card is never executed here, the consultant confirms it.
 * Call it outside a transaction, on the request thread of a `@TenantAgnostic` endpoint.
 */
@Component
class PortfolioAssistantAgent(
    private val gateway: DefaultAiGateway,
    private val tools: PortfolioTools,
    private val actions: AssistantActions,
    private val redactor: Redactor,
    private val properties: AssistantAgentProperties,
    private val clock: Clock = Clock.systemUTC(),
) {
    val enabled: Boolean get() = properties.enabled

    /** [owner] keys the pause after a 429 (the AI Service is paced per tenant: a person here). */
    fun answer(owner: String, question: String, history: List<AiTurn>, consulting: (String) -> Unit): AgentResult {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) {
            "call PortfolioAssistantAgent.answer() outside a transaction: it holds the database connection while the LLM runs"
        }
        if (!properties.enabled) return AgentResult.NotUsed(fallback = false)
        // The AI Service reads the area to answer with the prompt that never mixes clients (ADR 0029): trusted, from the core.
        val audience = PORTFOLIO_AUDIENCE + ("actions" to actions.portfolioContextActions())
        val context = gateway.questionContext(AiQuestionRequest(question = question, history = history)) + ("assistant" to audience)
        return Turn(TenantId(UUID.nameUUIDFromBytes("portfolio:$owner".toByteArray())), context, consulting)
            .run(clock.instant().plus(properties.deadline))
    }

    private inner class Turn(private val pacing: TenantId, private val context: Map<String, Any?>, private val consulting: (String) -> Unit) {
        private val definitions = tools.definitions.map { it.toMap() } + tools.proposalDefinitions
        private val sections = LinkedHashMap<String, String>()
        /** The proposals the model made and the core accepted, one per operation, client and subject (ADR 0030). */
        private val recorded = LinkedHashMap<Triple<java.util.UUID?, String, Any>, ProposedAction>()
        /** The records each client's tools showed in this turn: a proposal may name only its own client's. */
        private val entities = HashMap<TenantId, MutableList<AssistantEntity>>()
        private var proposalSections = 0
        private val trace = mutableListOf<String>()
        private var past: List<Map<String, Any?>> = emptyList()
        private var toolRuns = 0
        private var mustAnswer = false

        fun run(deadline: java.time.Instant): AgentResult {
            var modelCalls = 0
            while (true) {
                val remaining = Duration.between(clock.instant(), deadline)
                if (remaining.isNegative || remaining.isZero) throw AiServiceUnavailableException(null, AiServiceUnavailableException.UNREACHABLE)
                if (modelCalls + 1 >= properties.maxSteps) mustAnswer = true
                val body = body(remaining)
                if (modelCalls == 0 && !gateway.fits(body)) return AgentResult.NotUsed(fallback = false)
                val finalOnly = mustAnswer
                modelCalls++
                val step = try {
                    gateway.agentTurn(body, pacing)
                } catch (rejected: AiDraftRejectedException) {
                    return answered(null, rejected, modelCalls)
                }
                if (step["kind"] == FINAL) return finalAnswer(step["draft"] as Map<*, *>, modelCalls)
                val calls = (step["toolCalls"] as List<*>).map { it as Map<*, *> }
                if (finalOnly || calls.map { it["id"] }.toSet().size != calls.size) {
                    return answered(null, AiDraftRejectedException(AiDraftRejection.INVALID_FORMAT, step["model"] as? String, step["promptVersion"] as? String), modelCalls)
                }
                val results = calls.mapIndexed { index, call -> resultOf(index, call) }
                past = past + buildMap {
                    put("toolCalls", calls)
                    put("results", results)
                    (step["text"] as String?)?.let { put("text", it) }
                    (step["opaque"] as String?)?.let { put("opaque", it) }
                }
            }
        }

        private fun finalAnswer(draft: Map<*, *>, modelCalls: Int): AgentResult {
            @Suppress("UNCHECKED_CAST")
            val body = draft as Map<String, Any?>
            return try {
                // `recorded`: only the cards the model made through its propose tools and the core accepted; no tag in the text is read.
                answered(gateway.checkAnswer(body, context, sections.toMap(), emptyList(), recorded = recorded.values.toList(), issueToTenant = false), null, modelCalls)
            } catch (rejected: AiDraftRejectedException) {
                answered(null, rejected, modelCalls)
            }
        }

        private fun answered(draft: pt.alinha.core.aigateway.AiDraft?, rejected: AiDraftRejectedException?, modelCalls: Int) =
            AgentResult.Answered(draft, rejected, modelCalls, trace.toList())

        private fun body(remaining: Duration): Map<String, Any?> = mapOf(
            "task" to "question",
            "context" to context,
            "tools" to definitions,
            "steps" to past,
            "finalOnly" to mustAnswer,
            "timeoutSeconds" to (remaining.seconds - ANSWER_MARGIN_SECONDS).coerceIn(MIN_TIMEOUT_SECONDS, MAX_TURN_TIMEOUT_SECONDS).toInt(),
        )

        private fun resultOf(index: Int, call: Map<*, *>): Map<String, Any?> {
            val name = call["name"] as String
            tools.proposalTools[name]?.let { return proposalResult(index, call, it) }
            val definition = tools.definition(name)
            val sectionId = newSectionId(OrganizationContextCollector.SOURCE_PREFIX + (definition?.name ?: UNKNOWN).replace('_', '-'))
            val outcome = outcomeOf(index, definition, call["arguments"] as Map<*, *>)
            trace += "${definition?.name ?: UNKNOWN}:${outcome.status}"
            val label = labelOf(definition, outcome)
            sections[sectionId] = label
            return mapOf(
                "callId" to call["id"] as String,
                "sectionId" to sectionId,
                "label" to label,
                "status" to outcome.status,
                "facts" to if (outcome.status == PortfolioTools.OK) factsOf(outcome.facts) else emptyList<Any>(),
            )
        }

        /**
         * A `propose_*` call (ADR 0030), handled here and never by plugin code. It counts towards the turn's limits. A valid one
         * is kept for the answer's cards; an invalid one is answered with the reason, so the model can correct it. Its result
         * is the core's note, never a source to cite.
         */
        private fun proposalResult(index: Int, call: Map<*, *>, tool: ProposalTool): Map<String, Any?> {
            val outcome = proposalOutcome(index, tool, call["arguments"] as Map<*, *>)
            trace += "${tool.name}:${outcome.first}"
            proposalSections++
            val note = outcome.second?.let { listOf(mapOf("label" to PROPOSAL_NOTE, "value" to cut(it, OrganizationContextCollector.MAX_VALUE_CHARS))) }.orEmpty()
            return mapOf(
                "callId" to call["id"] as String,
                "sectionId" to if (proposalSections == 1) PROPOSAL_SECTION else "$PROPOSAL_SECTION-$proposalSections",
                "label" to PROPOSAL_LABEL,
                "status" to outcome.first,
                "facts" to if (outcome.first == PortfolioTools.OK || outcome.first == PortfolioTools.INVALID) note else emptyList<Any>(),
            )
        }

        private fun proposalOutcome(index: Int, tool: ProposalTool, arguments: Map<*, *>): Pair<String, String?> {
            if (index >= properties.maxCallsPerStep || toolRuns >= properties.maxCallsPerTurn) return LIMIT to null
            toolRuns++
            consulting(PREPARING_PROPOSAL)
            return when (val check = tools.propose(tool, arguments, entities)) {
                is ProposalCheck.Rejected -> (if (check.denied) DENIED else PortfolioTools.INVALID) to check.reason.takeUnless { check.denied }
                is ProposalCheck.Accepted -> {
                    val card = check.action
                    val key = Triple(card.organizationId, card.actionId, card.subject() ?: card.params)
                    if (key !in recorded && recorded.size >= AssistantActions.MAX_PROPOSALS) {
                        PortfolioTools.INVALID to "at most ${AssistantActions.MAX_PROPOSALS} proposals per answer: do not propose more"
                    } else {
                        // The same operation on the same subject for the same client again replaces the earlier proposal.
                        recorded[key] = card
                        PortfolioTools.OK to "proposal recorded for ${card.organizationName}; the person will confirm it on a card. Do not say it was done."
                    }
                }
            }
        }

        private fun outcomeOf(index: Int, definition: PortfolioTools.Definition?, arguments: Map<*, *>): PortfolioToolResult {
            if (definition == null) return PortfolioToolResult(DENIED)
            if (index >= properties.maxCallsPerStep || toolRuns >= properties.maxCallsPerTurn) return PortfolioToolResult(LIMIT)
            val args = argumentsOf(definition, arguments) ?: return PortfolioToolResult(PortfolioTools.INVALID)
            toolRuns++
            consulting(definition.progress)
            return tools.run(definition.name, args).also { result ->
                result.organization?.let { entities.getOrPut(it) { mutableListOf() } += result.entities.take(AssistantContextSection.MAX_FACTS).filter { e -> e.id.isNotBlank() && e.label.isNotBlank() } }
            }
        }

        private fun argumentsOf(definition: PortfolioTools.Definition, arguments: Map<*, *>): Map<String, Any?>? {
            val args = LinkedHashMap<String, Any?>()
            for (param in definition.params) {
                val value = AssistantParams.written(param, arguments[param.name])
                if (value == null) {
                    if (param.required) return null
                    continue
                }
                args[param.name] = AssistantParams.check(param, value) ?: return null
            }
            return args
        }

        /** The section's label names the client it is about, redacted like its facts (RNF13). */
        private fun labelOf(definition: PortfolioTools.Definition?, outcome: PortfolioToolResult): String {
            val base = definition?.label ?: UNKNOWN_LABEL
            val subject = outcome.subject?.takeIf { outcome.status == PortfolioTools.OK } ?: return base
            val redacted = redactor.redact(mapOf("label" to "$base: $subject"), emptySet())["label"] as String
            return cut(redacted, OrganizationContextCollector.MAX_LABEL_CHARS)
        }

        private fun newSectionId(base: String): String {
            var id = base
            var n = 2
            while (id in sections) id = "$base-${n++}"
            return id
        }

        private fun factsOf(facts: List<AssistantFact>): List<Map<String, String>> {
            val bounded = facts.take(AssistantContextSection.MAX_FACTS)
                .filter { it.label.isNotBlank() && it.value.isNotBlank() }
                .map { mapOf("label" to cut(it.label.trim(), BEFORE_REDACTION), "value" to cut(it.value.trim(), BEFORE_REDACTION)) }
            val redacted = redactor.redact(mapOf("facts" to bounded), emptySet())["facts"] as List<*>
            return redacted.map { raw ->
                val fact = raw as Map<*, *>
                mapOf(
                    "label" to cut(fact["label"] as String, OrganizationContextCollector.MAX_LABEL_CHARS),
                    "value" to cut(fact["value"] as String, OrganizationContextCollector.MAX_VALUE_CHARS),
                )
            }
        }
    }

    private fun cut(text: String, max: Int): String = when {
        text.length <= max -> text
        Character.isHighSurrogate(text[max - 1]) -> text.substring(0, max - 1)
        else -> text.substring(0, max)
    }

    private companion object {
        /** Who is asking: the consultant, across several clients, with the operations a client's page offers (proposed, never run) and no handoff. */
        val PORTFOLIO_AUDIENCE: Map<String, Any?> = mapOf("role" to "consultant", "area" to "portfolio", "canHandoff" to false)
        const val FINAL = "final"
        const val DENIED = "denied"
        const val LIMIT = "limit"
        const val UNKNOWN = "unknown"
        const val PREPARING_PROPOSAL = "A preparar a proposta para si…"
        const val PROPOSAL_SECTION = OrganizationContextCollector.SOURCE_PREFIX + "proposal"
        const val PROPOSAL_LABEL = "Proposta"
        const val PROPOSAL_NOTE = "Result"
        const val UNKNOWN_LABEL = "Dados do portfolio"
        const val BEFORE_REDACTION = 2_000
        const val ANSWER_MARGIN_SECONDS = 10
        const val MIN_TIMEOUT_SECONDS = 5L
    }
}
