package pt.alinha.core.access.internal

import pt.alinha.pluginapi.NavArea

/** Realm roles the platform knows, and the shell area each one opens. */
object Roles {
    /**
     * Mirrors the shell's routing (`frontend/shell/src/session/permissions.ts`): consultants work in
     * `/portfolio` and `/portfolio/:org` (areas [NavArea.CONSULTANT] and [NavArea.PORTFOLIO], ADR 0006), the client's people in `/org/:org`, a new account (`registrant`, ADR 0004) only in `/onboarding`.
     */
    private val AREAS: Map<String, Set<NavArea>> = mapOf(
        "consultant" to setOf(NavArea.CONSULTANT, NavArea.PORTFOLIO),
        "responsible" to setOf(NavArea.CLIENT),
        "analyst" to setOf(NavArea.CLIENT),
        "registrant" to setOf(NavArea.ONBOARDING),
    )

    val KNOWN: Set<String> = AREAS.keys

    fun areasFor(roles: Set<String>): Set<NavArea> = roles.flatMap { AREAS[it].orEmpty() }.toSet()

    /** Roles that open [area]. */
    fun opening(area: NavArea): Set<String> = AREAS.filterValues { area in it }.keys
}
