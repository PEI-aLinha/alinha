package pt.alinha.core.tenant.internal

import org.springframework.core.Ordered
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import pt.alinha.core.identity.internal.ExpiringCache
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Duration

/** Short: a change made in Keycloak's console, not through the platform, shows within half a minute. */
private val MEMBERS_TTL: Duration = Duration.ofSeconds(30)

/** Organizations whose member list is kept at most. */
private const val MEMBERS_CACHE_MAX = 1_000

/**
 * Each organization's members as the identity provider lists them, for a short time (#286): listing them costs one
 * call per member (see [KeycloakIdentityDirectory.members]), and screens such as the risk owners ask on every load.
 *
 * Every change of membership made through the platform calls [evict]: at once, and again when its transaction
 * completes, after any compensation (a rolled back join or removal), so a list read half-way is never kept.
 */
internal class TenantMembersCache(clock: Clock) {
    private val cache = ExpiringCache<TenantId, List<DirectoryMember>>(MEMBERS_TTL, MEMBERS_CACHE_MAX, clock)

    fun members(tenant: TenantId, load: () -> List<DirectoryMember>): List<DirectoryMember> = cache.getOrPut(tenant, load)

    fun evict(tenant: TenantId) {
        cache.invalidate(tenant)
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            // Last: after the compensations (LeaveOnRollback, RejoinOnRollback) have put the identity provider back.
            override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE

            override fun afterCompletion(status: Int) = cache.invalidate(tenant)
        })
    }
}
