package pt.alinha.core.compliance

import java.util.UUID

/**
 * The actions of the current tenant's remediation roadmap, by id only. Implemented by the assessment plugin, which
 * owns the roadmap; read by plugins that link their own records to roadmap actions (Risk & Assets links a risk's
 * mitigation to the actions that reduce it, US36).
 *
 * It lives in the core so that the assessment plugin can read Risk & Assets' public API (risk levels) without the
 * two plugins depending on each other in a cycle. Inject it with `ObjectProvider` and treat a missing bean as
 * "no roadmap".
 */
interface RoadmapActions {
    /**
     * The actions of the current tenant's latest roadmap whose id is in [ids], for the current tenant
     * ([pt.alinha.core.tenant.TenantContext]; use `runAs` outside a request). An id of another tenant, of an older
     * roadmap or of nothing is simply absent from the result, so callers can refuse it (RNF03).
     */
    fun find(ids: Collection<UUID>): List<RoadmapActionRef>

    /**
     * Adds a proposed action titled [title] (already validated by the caller) at the end of the current tenant's
     * latest roadmap, in the caller's transaction, audited by the implementation. So a record that links it and the
     * new action are saved, or rolled back, together. Null when the tenant has no roadmap, or when the implementation
     * only reads (the default).
     */
    fun addProposed(title: String): RoadmapActionRef? = null

    /**
     * Whether the consultant has validated the current tenant's latest roadmap (`RoadmapValidated`). Until then the
     * client sees neither the roadmap nor the risk register built on it (alinha#240). False with no roadmap, and in
     * the default implementation.
     *
     * The answer is for the tenant of the call, as [find]: read it from [pt.alinha.core.tenant.TenantContext] every
     * time. Never cache it across requests or tenants, and use `runAs` on another thread (RNF03).
     */
    fun isValidated(): Boolean = false
}

/** A roadmap action as other plugins may know it: ids only, no text. [controlId] is null for a proposed action. */
data class RoadmapActionRef(
    val id: UUID,
    val roadmapId: UUID,
    val controlId: String?,
)
