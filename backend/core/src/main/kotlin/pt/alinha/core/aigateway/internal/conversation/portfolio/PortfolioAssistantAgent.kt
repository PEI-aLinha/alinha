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
import pt.alinha.core.aigateway.internal.AssistantParams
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
 * answer is checked like any other. There are no proposals: a write happens in the client's own page (ADR 0019).
 * Call it outside a transaction, on the request thread of a `@TenantAgnostic` endpoint.
 */
@Component
class PortfolioAssistantAgent(
    private val gateway: DefaultAiGateway,
    private val tools: PortfolioTools,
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
        val context = gateway.questionContext(AiQuestionRequest(question = question, history = history)) + ("assistant" to PORTFOLIO_AUDIENCE)
        return Turn(TenantId(UUID.nameUUIDFromBytes("portfolio:$owner".toByteArray())), context, consulting)
            .run(clock.instant().plus(properties.deadline))
    }

    private inner class Turn(private val pacing: TenantId, private val context: Map<String, Any?>, private val consulting: (String) -> Unit) {
        private val definitions = tools.definitions.map { it.toMap() }
        private val sections = LinkedHashMap<String, String>()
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
                // `recorded = emptyList()`: this assistant proposes nothing, so nothing the model wrote as a card is read.
                answered(gateway.checkAnswer(body, context, sections.toMap(), emptyList(), recorded = emptyList(), issueToTenant = false), null, modelCalls)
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

        private fun outcomeOf(index: Int, definition: PortfolioTools.Definition?, arguments: Map<*, *>): PortfolioToolResult {
            if (definition == null) return PortfolioToolResult(DENIED)
            if (index >= properties.maxCallsPerStep || toolRuns >= properties.maxCallsPerTurn) return PortfolioToolResult(LIMIT)
            val args = argumentsOf(definition, arguments) ?: return PortfolioToolResult(PortfolioTools.INVALID)
            toolRuns++
            consulting(definition.progress)
            return tools.run(definition.name, args)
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
        /** Who is asking: the consultant, across several clients, with no operation to propose and no handoff. */
        val PORTFOLIO_AUDIENCE: Map<String, Any?> = mapOf("role" to "consultant", "area" to "portfolio", "actions" to emptyList<Any>(), "canHandoff" to false)
        const val FINAL = "final"
        const val DENIED = "denied"
        const val LIMIT = "limit"
        const val UNKNOWN = "unknown"
        const val UNKNOWN_LABEL = "Dados do portfolio"
        const val BEFORE_REDACTION = 2_000
        const val ANSWER_MARGIN_SECONDS = 10
        const val MIN_TIMEOUT_SECONDS = 5L
    }
}
