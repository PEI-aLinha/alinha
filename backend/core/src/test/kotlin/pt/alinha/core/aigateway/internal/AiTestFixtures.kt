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
