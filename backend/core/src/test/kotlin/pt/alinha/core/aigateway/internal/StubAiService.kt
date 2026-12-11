package pt.alinha.core.aigateway.internal

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Deterministic AI Service for tests: no HTTP, no LLM. Records every request body; by default answers with a valid
 * draft that cites [SOURCE]. Set [response] to answer anything else.
 */
class StubAiService : AiServiceClient {
    val requests: MutableList<Map<String, Any?>> = CopyOnWriteArrayList()

    var response: (Map<String, Any?>) -> Map<String, Any?> = { body -> validDraft(actionIds = actionIds(body)) }

    /** What `GET /v1/excerpts` answers for a reference: its text, or null for "unknown"; throw to simulate an outage. */
    var excerpts: (String) -> String? = { "Texto do artigo." }
    val excerptRequests: MutableList<String> = CopyOnWriteArrayList()

    override fun getExcerpt(reference: String): String? {
        excerptRequests += reference
        return excerpts(reference)
    }

    override fun createDraft(body: Map<String, Any?>): Map<String, Any?> {
        requests += body
        return response(body)
    }

    /** The bodies of `POST /v1/agent/turns`, and what it answers; by default a final draft. */
    val turns: MutableList<Map<String, Any?>> = CopyOnWriteArrayList()
    var turn: (Map<String, Any?>) -> Map<String, Any?> = { finalStep("Boa prática: reveja os acessos.", kind = "guidance") }

    override fun createAgentTurn(body: Map<String, Any?>): Map<String, Any?> {
        turns += body
        return turn(body)
    }

    companion object {
        /** A reference of the real knowledge index (ai/known-sources.json). */
        const val SOURCE = "Regulamento 756/2026, art. 1.º"
        const val GENERATED_AT = "2026-12-01T10:00:00Z"

        /** The ids the request asked about (`context.actions`). */
        fun actionIds(body: Map<String, Any?>): List<String> =
            ((body["context"] as Map<*, *>)["actions"] as? List<*>).orEmpty()
                .map { (it as Map<*, *>)["id"] as String }

        /** A `tool_calls` step asking for [calls] (name to arguments), with ids `call_<n>_<i>`. */
        fun toolStep(
            vararg calls: Pair<String, Map<String, Any?>>,
            step: Int = 1,
            text: String? = "Vou ver os dados.",
            opaque: String? = "state-$step",
        ): Map<String, Any?> = buildMap {
            put("kind", "tool_calls")
            put("toolCalls", calls.mapIndexed { i, (name, args) -> mapOf("id" to "call_${step}_$i", "name" to name, "arguments" to args) })
            text?.let { put("text", it) }
            opaque?.let { put("opaque", it) }
            put("model", "stub")
            put("promptVersion", "question.v8")
        }

        /** A `final` step whose draft is [text], citing [organization] sections and no legislation. */
        fun finalStep(text: String, vararg organization: String, kind: String = "organization"): Map<String, Any?> = mapOf(
            "kind" to "final",
            "draft" to mapOf(
                "text" to text,
                "model" to "stub",
                "promptVersion" to "question.v8",
                "sources" to emptyList<String>(),
                "generatedAt" to GENERATED_AT,
                "aiGenerated" to true,
                "requiresHumanReview" to true,
                "organizationSources" to organization.map { mapOf("kind" to "organization", "id" to it) },
                "answerKind" to kind,
            ),
        )

        fun validDraft(sources: List<String> = listOf(SOURCE), actionIds: List<String> = emptyList()): Map<String, Any?> = mapOf(
            "text" to "Rascunho do roteiro ${sources.joinToString(" ") { "[$it]" }}.",
            "model" to "stub",
            "promptVersion" to "roadmap.v2",
            "sources" to sources,
            "generatedAt" to GENERATED_AT,
            "aiGenerated" to true,
            "requiresHumanReview" to true,
            "items" to actionIds.mapIndexed { i, id ->
                mapOf("actionId" to id, "rank" to i + 1, "rationale" to "Porque sim [${sources.first()}].", "sources" to sources)
            },
        )
    }
}
