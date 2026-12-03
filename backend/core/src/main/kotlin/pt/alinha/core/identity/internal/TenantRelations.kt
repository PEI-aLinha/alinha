package pt.alinha.core.identity.internal

import pt.alinha.pluginapi.TenantId

/** Who is recorded in an organization's own data, so a former member or consultant keeps their name there. */
interface TenantRelations {
    /** The subjects of [subjects] recorded in [tenant]'s data. */
    fun related(tenant: TenantId, subjects: Set<String>): Set<String>
}
