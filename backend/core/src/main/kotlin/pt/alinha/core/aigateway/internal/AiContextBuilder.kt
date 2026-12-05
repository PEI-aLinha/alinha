package pt.alinha.core.aigateway.internal

import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.AiRequest
import pt.alinha.core.compliance.ControlStatus
import pt.alinha.core.tenant.TenantContext

/**
 * Builds the context sent to the AI Service, in three sections:
 * - `assessment` and `actions`: platform data, from the catalogue and the Compliance Engine (read-only, RNF05);
 * - `untrusted`: everything the client wrote, grouped by kind. Only data, never instructions (prompt injection).
 *
 * `actions` is the contract's list for the "roadmap" and "explanation" tasks: one `{id, title, status, level,
 * reference}` per gap of the evaluation, in catalogue order, whose `id` is the control id. The AI Service answers
 * with one item per action and searches the legislation once per action.
 *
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
        require(evaluation.framework == catalogue.framework && evaluation.catalogueVersion == catalogue.version) {
            "evaluation of ${evaluation.framework} v${evaluation.catalogueVersion}, " +
                "catalogue ${catalogue.framework} v${catalogue.version}"
        }
        val controls = catalogue.controls.associateBy { it.id }
        val unknown = evaluation.gaps.map { it.controlId }.filter { it !in controls }
        require(unknown.isEmpty()) { "controls not in ${catalogue.framework} v${catalogue.version}: $unknown" }
        val references = catalogue.requirements.associate { it.id to it.reference }

        val actions = evaluation.gaps.map { gap ->
            mapOf(
                "id" to gap.controlId,
                "title" to controls.getValue(gap.controlId).title,
                "status" to gap.status.wire(),
                "level" to gap.level,
                "reference" to gap.requirementIds.mapNotNull(references::get).joinToString("; ").ifEmpty { null },
            ).filterValues { it != null }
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
            "actions" to actions,
            "untrusted" to request.clientData
                .groupBy({ it.kind }, { it.content })
                .entries.sortedBy { it.key.ordinal }
                .associate { (kind, contents) -> kind.key to contents },
        )
    }
}

/** The enum's JSON name (its @JsonProperty values are the lower-case names). */
private fun ControlStatus.wire() = name.lowercase()
