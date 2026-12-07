package pt.alinha.core.compliance

import java.util.UUID

/**
 * The actions of the current tenant's remediation roadmaps, by id only. Implemented by the assessment plugin, which
 * owns the roadmap; read by plugins that link their own records to roadmap actions (Risk & Assets links a risk's
 * mitigation to the actions that reduce it, US36).
 *
 * It lives in the core so that the assessment plugin can read Risk & Assets' public API (risk levels) without the
 * two plugins depending on each other in a cycle. Inject it with `ObjectProvider` and treat a missing bean as
 * "no roadmap".
 *
 * There is one roadmap per assessment, and so one current roadmap **per framework** (the newest roadmap of an assessment
 * of that framework): a SOC-CMM submit never hides the NIS2/QNRCS roadmap (ADR 0015: maturity and compliance are never
 * compared). Where no framework is given, the default is the NIS2/QNRCS roadmap when the tenant has one, else its
 * newest roadmap of any framework (the behaviour before roadmaps were per framework).
 */
interface RoadmapActions {
    /**
     * The current tenant's actions whose id is in [ids] ([pt.alinha.core.tenant.TenantContext]; use `runAs` outside
     * a request): those of its current roadmap of every framework, and the proposed actions of any of its roadmaps,
     * since a proposed action outlives the next submit. An id of another tenant, of an action an older roadmap
     * generated from a control, or of nothing is simply absent from the result, so callers can refuse it (RNF03).
     */
    fun find(ids: Collection<UUID>): List<RoadmapActionRef>

    /**
     * Adds a proposed action titled [title] at the end of the current tenant's default roadmap, in the caller's
     * transaction, audited by the implementation. So a record that links it and the new action are saved, or rolled
     * back, together. Null only when the tenant has no roadmap yet, so a caller can answer that as a validation error.
     * An implementation that only reads (the default) throws [UnsupportedOperationException]: a wiring fault, never a
     * user error.
     *
     * The caller validates [title] for its user (field errors), and the implementation validates it again, trimmed:
     * not blank, 5 to 1000 characters, as `POST /roadmap/actions`. Out of bounds it throws [IllegalArgumentException]
     * and writes nothing, so a caller that skips its own check cannot store an empty or oversized action.
     *
     * It writes to the roadmap, so the caller of the current request needs `roadmap:edit` on top of the caller's own
     * endpoint permission: require it with [pt.alinha.core.access.Permissions] before writing anything. An
     * implementation that writes requires it too (403), so a caller that forgets never adds roadmap actions under
     * another permission.
     */
    fun addProposed(title: String): RoadmapActionRef? =
        throw UnsupportedOperationException("${javaClass.name} cannot add roadmap actions")

    /**
     * Whether the consultant has validated the current tenant's current **default** roadmap (`RoadmapValidated`): the
     * NIS2/QNRCS one when the tenant has it, else its newest of any framework, as `GET /roadmap` shows. Until then the
     * client sees neither the roadmap nor the risk register built on it (alinha#240). Another framework's roadmap never
     * gates it (a SOC-CMM submit does not hide a validated NIS2/QNRCS register, ADR 0015), but a new submit of the
     * default framework plans a new draft roadmap and so hides the register again until that one is validated.
     *
     * Fails closed: false with no roadmap, and in the default implementation. So a test double or wiring without the
     * assessment plugin hides the register from everyone without the draft permission; that is intended, not a bug.
     *
     * The answer is for the tenant of the call, as [find]: read it from [pt.alinha.core.tenant.TenantContext] every
     * time. Never cache it across requests or tenants, and use `runAs` on another thread (RNF03).
     */
    fun isValidated(): Boolean = false

    /**
     * [addProposed] on the current roadmap of [framework] (a catalogue id such as `soc-cmm`); null [framework] is the
     * default roadmap, as [addProposed] with the title only. Null also when the tenant has no roadmap of [framework].
     * The default implementation only knows the default roadmap, so an implementation written before roadmaps were
     * per framework keeps working for callers that send none.
     */
    fun addProposed(title: String, framework: String?): RoadmapActionRef? =
        if (framework == null) addProposed(title) else throw UnsupportedOperationException(
            "${javaClass.name} cannot add roadmap actions to a framework's roadmap",
        )
}

/**
 * A roadmap action as other plugins may know it: ids only, no text. [roadmapId] is the roadmap the action belongs to,
 * which for a proposed action may be older than the latest. [controlId] is null for a proposed action.
 */
data class RoadmapActionRef(
    val id: UUID,
    val roadmapId: UUID,
    val controlId: String?,
)
