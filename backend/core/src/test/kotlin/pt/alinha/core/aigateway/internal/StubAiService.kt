package pt.alinha.core.aigateway.internal

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Deterministic AI Service for tests: no HTTP, no LLM. Records every request body; by default answers like the real
 * one: one item per action of `context.actions`, ranked 1..n for "roadmap", each citing [SOURCE]. Set [response] to
 * answer anything else.
 */
class StubAiService : AiServiceClient {
    val requests: MutableList<Map<String, Any?>> = CopyOnWriteArrayList()

    var response: (Map<String, Any?>) -> Map<String, Any?> = { validDraft(it) }

    override fun createDraft(body: Map<String, Any?>): Map<String, Any?> {
        requests += body
        return response(body)
    }

    companion object {
        /** A reference of the real knowledge index (ai/known-sources.json). */
        const val SOURCE = "Regulamento 756/2026, art. 1.º"
        const val GENERATED_AT = "2026-12-01T10:00:00Z"

        /** The answer to [request]: one item per action it sent, each citing [sources]. */
        fun validDraft(request: Map<String, Any?>, sources: List<String> = listOf(SOURCE)): Map<String, Any?> {
            val ranked = request["task"] == "roadmap"
            val actions = ((request["context"] as Map<*, *>)["actions"] as List<*>).map { (it as Map<*, *>)["id"] as String }
            val citation = sources.joinToString(" ") { "[$it]" }
            val items = actions.mapIndexed { i, id ->
                mapOf("actionId" to id, "rationale" to "Fazer $id $citation.", "sources" to sources) +
                    if (ranked) mapOf("rank" to i + 1) else emptyMap()
            }
            return mapOf(
                "text" to items.joinToString("\n") { "${it["actionId"]}: ${it["rationale"]}" },
                "model" to "stub",
                "promptVersion" to if (ranked) "roadmap.v3" else "explanation.v1",
                "sources" to sources,
                "generatedAt" to GENERATED_AT,
                "aiGenerated" to true,
                "requiresHumanReview" to true,
                "items" to items,
            )
        }
    }
}
