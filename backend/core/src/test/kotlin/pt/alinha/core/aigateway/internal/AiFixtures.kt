package pt.alinha.core.aigateway.internal

import pt.alinha.core.compliance.Catalogue
import pt.alinha.core.compliance.Control
import pt.alinha.core.compliance.ControlEvaluation
import pt.alinha.core.compliance.ControlStatus
import pt.alinha.core.compliance.Evaluation
import pt.alinha.core.compliance.Gap
import pt.alinha.core.compliance.GapReason
import pt.alinha.core.compliance.Requirement
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId

/** A small nis2-qnrcs v1 catalogue: controls C-1..C-3 at the basic level, R-1 -> C-2 and R-2 -> C-1, C-3. */
internal val AI_CATALOGUE = Catalogue(
    framework = "nis2-qnrcs",
    version = 1,
    title = "NIS2",
    sources = listOf("Decreto-Lei n.º 125/2025"),
    requirements = listOf(
        Requirement("R-1", "Ref R-1", "Texto R-1", controls = listOf("C-2")),
        Requirement("R-2", "Ref R-2", "Texto R-2", controls = listOf("C-1", "C-3")),
    ),
    controls = listOf("C-1", "C-2", "C-3").map { Control(it, "Título $it", "basic", false, emptyList(), emptyList()) },
)

/**
 * An evaluation of [AI_CATALOGUE] with [statuses] per control, as the Compliance Engine would give it: every control
 * that is not compliant is a gap, with the requirements that point to it.
 */
internal fun aiEvaluation(statuses: Map<String, ControlStatus>): Evaluation {
    val controls = statuses.map { (id, status) ->
        ControlEvaluation(id, "basic", status, "C", if (status == ControlStatus.COMPLIANT) null else REASON)
    }
    val gaps = controls.filter { it.status != ControlStatus.COMPLIANT }.map { control ->
        val requirements = AI_CATALOGUE.requirements.filter { control.controlId in it.controls }.map { it.id }
        Gap(control.controlId, requirements, control.level, control.status, REASON)
    }
    val compliant = controls.count { it.status == ControlStatus.COMPLIANT }
    return Evaluation(
        engineVersion = "rules.v1",
        currentLevel = null,
        targetLevel = "basic",
        coverage = if (controls.isEmpty()) 0.0 else compliant.toDouble() / controls.size,
        controls = controls,
        framework = AI_CATALOGUE.framework,
        catalogueVersion = AI_CATALOGUE.version,
        domains = emptyList(),
        gaps = gaps,
    )
}

private val REASON = GapReason.ANSWERED_NO

/** Always the same tenant; runAs is not used by the builder. */
internal class FixedTenant(private val tenant: TenantId) : TenantContext {
    override fun current() = tenant
    override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
    override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
}
