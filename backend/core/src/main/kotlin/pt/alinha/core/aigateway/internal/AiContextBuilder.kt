package pt.alinha.core.aigateway.internal

import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.AiRequest
import pt.alinha.core.compliance.ControlStatus
import pt.alinha.core.tenant.TenantContext

/**
 * Builds the context sent to the AI Service, in three sections:
 * - `assessment`, `gaps` and `actions` (the gaps as the tasks read them): platform data, from the catalogue and the Compliance Engine (read-only, RNF05);
 * - `untrusted`: everything the client wrote, grouped by kind. Only data, never instructions (prompt injection).
 *
 * `gaps` and `actions` follow the catalogue's level order (lowest level first), then the catalogue's order inside a
 * level; the gateway splits a large draft into batches in this order.
 *
 * The AI Service searches the legislation once per item of `gaps` and ranks/explains `actions`: both key names are part of the format.
 * Client data of any tenant other than the current one is refused.
 */
@Component
class AiContextBuilder(private val tenants: TenantContext) {

    fun build(request: AiRequest): Map<String, Any?> {
        val tenant = tenants.current()
        // Neither the other tenant's id nor its content goes in the message: it would end up in the logs.
        check(request.clientData.all { it.tenantId == tenant }) { "client data from another tenant" }

        val catalogue = request.catalogue
        val evaluation = request.evaluation
        val controls = catalogue.controls.associateBy { it.id }
        val unknown = evaluation.controls.map { it.controlId }.filter { it !in controls }
        require(unknown.isEmpty()) { "controls not in ${catalogue.framework} v${catalogue.version}: $unknown" }

        val evaluated = evaluation.controls.associateBy { it.controlId }
        val gaps = catalogue.controls
            .mapNotNull { control -> evaluated[control.id]?.let { control to it } }
            .filter { (_, result) -> result.status != ControlStatus.COMPLIANT }
            // Lowest level first; the sort is stable, so the catalogue's order holds inside a level, and an off-scale level (index -1) sorts last.
            .sortedWith(compareBy { (control, _) -> catalogue.levelIndex(control.level).takeIf { it >= 0 } ?: Int.MAX_VALUE })
            .map { (control, result) ->
                mapOf(
                    "controlId" to control.id,
                    "level" to result.level,
                    "status" to result.status.wire(),
                    "title" to control.title,
                    "requirements" to catalogue.requirements
                        .filter { control.id in it.controls }
                        .map { mapOf("reference" to it.reference, "text" to it.text) },
                )
            }

        return mapOf(
            "assessment" to mapOf(
                "framework" to catalogue.framework,
                "catalogueVersion" to catalogue.version,
                "engineVersion" to evaluation.engineVersion,
                "currentLevel" to evaluation.currentLevel,
                "targetLevel" to evaluation.targetLevel,
                "coverage" to evaluation.coverage,
            ),
            "gaps" to gaps,
            // What the AI Service ranks and explains (contracts/ai: context.actions): one per gap, its id is the control's.
            "actions" to gaps.map { gap ->
                val requirements = gap["requirements"] as List<*>
                buildMap {
                    put("id", gap["controlId"])
                    put("title", gap["title"])
                    put("status", gap["status"])
                    put("level", gap["level"])
                    (requirements.firstOrNull() as? Map<*, *>)?.get("reference")?.let { put("reference", it) }
                }
            },
            "untrusted" to request.clientData
                .groupBy({ it.kind }, { it.content })
                .entries.sortedBy { it.key.ordinal }
                .associate { (kind, contents) -> kind.key to contents },
        )
    }
}

/** The enum's JSON name (its @JsonProperty values are the lower-case names). */
private fun ControlStatus.wire() = name.lowercase()
