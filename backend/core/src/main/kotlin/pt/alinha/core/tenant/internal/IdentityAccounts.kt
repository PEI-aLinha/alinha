package pt.alinha.core.tenant.internal

import pt.alinha.pluginapi.TenantId

/**
 * One account of the identity provider: its name and the organizations it is in, as a client user ([tenantId], the
 * `tenant_id` attribute) or as a consultant ([assignedTenants], the `tenants` attribute).
 */
data class DirectoryAccount(
    val subject: String,
    val name: String?,
    val tenantId: TenantId?,
    val assignedTenants: Set<TenantId>,
)

/**
 * Reads accounts, to show people's names (#204). Internal, like [IdentityDirectory], and implemented by the
 * same Keycloak client; a separate interface so plugins' test fakes of the others keep compiling.
 */
interface IdentityAccounts {
    /** The account of [subject], or null when there is none (deleted). Other failures throw. */
    fun account(subject: String): DirectoryAccount?

    /**
     * The accounts that are in [tenantId] now: its client users and the consultants assigned to it. Its cost depends
     * on the organization and the consultants only, never on which subjects a caller asks about.
     */
    fun accountsIn(tenantId: TenantId): List<DirectoryAccount>
}
