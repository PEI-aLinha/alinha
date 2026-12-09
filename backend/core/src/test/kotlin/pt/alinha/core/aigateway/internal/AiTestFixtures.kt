package pt.alinha.core.aigateway.internal

import pt.alinha.core.compliance.ControlEvaluation
import pt.alinha.core.compliance.ControlStatus
import pt.alinha.core.compliance.DomainEvaluation
import pt.alinha.core.compliance.Evaluation
import pt.alinha.core.compliance.Gap
import pt.alinha.core.compliance.GapReason

/** The QNRCS level every AI Gateway fixture uses. */
const val BASIC = "basic"

/** An evaluation of [statuses] (control id -> status), every control at [BASIC] and in domain "C". */
fun evaluationOf(statuses: Map<String, ControlStatus>): Evaluation {
    val controls = statuses.map { (id, status) ->
        ControlEvaluation(id, BASIC, status, domain = "C", reason = status.reason())
    }
    val compliant = controls.count { it.status == ControlStatus.COMPLIANT }
    return Evaluation(
        engineVersion = "rules.v1",
        currentLevel = null,
        targetLevel = BASIC,
        coverage = compliant.toDouble() / controls.size.coerceAtLeast(1),
        controls = controls,
        framework = "nis2-qnrcs",
        catalogueVersion = 1,
        domains = listOf(DomainEvaluation("C", currentLevel = null, targetLevel = BASIC)),
        gaps = controls.mapNotNull { c -> c.reason?.let { Gap(c.controlId, emptyList(), c.level, c.status, it) } },
    )
}

private fun ControlStatus.reason(): GapReason? = when (this) {
    ControlStatus.COMPLIANT -> null
    ControlStatus.PARTIAL -> GapReason.ANSWERED_PARTIAL
    else -> GapReason.ANSWERED_NO
}

/** A collector with no providers: a question gets no organization context, and nothing is looked up. */
fun noOrganizationContext(): OrganizationContextCollector = OrganizationContextCollector(
    emptyList(),
    object : pt.alinha.core.tenant.TenantContext {
        override fun current(): pt.alinha.pluginapi.TenantId = error("not used")
        override fun <T> runAs(tenantId: pt.alinha.pluginapi.TenantId, block: () -> T): T = error("not used")
        override fun <T> runAs(event: pt.alinha.pluginapi.DomainEvent, block: () -> T): T = error("not used")
    },
    object : pt.alinha.core.access.Permissions {
        override fun has(resource: String, action: String): Boolean = error("not used")
    },
)
