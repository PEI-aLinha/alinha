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
     * The current tenant's actions whose id is in [ids] ([pt.alinha.core.tenant.TenantContext]; use `runAs` outside
     * a request): those of its latest roadmap, and the proposed actions of any of its roadmaps, since a proposed
     * action outlives the next submit. An id of another tenant, of an action an older roadmap generated from a
     * control, or of nothing is simply absent from the result, so callers can refuse it (RNF03).
     */
    fun find(ids: Collection<UUID>): List<RoadmapActionRef>

    /**
     * Adds a proposed action titled [title] (already validated by the caller) at the end of the current tenant's
     * latest roadmap, in the caller's transaction, audited by the implementation. So a record that links it and the
     * new action are saved, or rolled back, together. Null only when the tenant has no roadmap yet, so a caller can
     * answer that as a validation error. An implementation that only reads (the default) throws
     * [UnsupportedOperationException]: a wiring fault, never a user error.
     *
     * It writes to the roadmap and checks no permission itself: the caller must first require `roadmap:edit` with
     * [pt.alinha.core.access.Permissions] (as the roadmap's own endpoint does), on top of its own endpoint's
     * permission, so no other permission ever adds roadmap actions.
     */
    fun addProposed(title: String): RoadmapActionRef? =
        throw UnsupportedOperationException("${javaClass.name} cannot add roadmap actions")
}

/** A roadmap action as other plugins may know it: ids only, no text. [controlId] is null for a proposed action. */
data class RoadmapActionRef(
    val id: UUID,
    val roadmapId: UUID,
    val controlId: String?,
)
