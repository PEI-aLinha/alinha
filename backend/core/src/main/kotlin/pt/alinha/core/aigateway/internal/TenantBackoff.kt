package pt.alinha.core.aigateway.internal

import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-tenant pause after the AI Service answers 429 (#318). The circuit breaker is shared by all tenants, so a 429 must
 * not open it (one tenant's rate would switch AI off for everyone); instead only that tenant waits, for the service's
 * `Retry-After` ([DEFAULT] when it sends none), at most [MAX]. In memory: after a restart the service answers 429 again.
 */
internal class TenantBackoff(private val clock: Clock = Clock.systemUTC()) {
    private val until = ConcurrentHashMap<TenantId, Instant>()

    /** How long [tenant] still has to wait, or null when it may call now. */
    fun remaining(tenant: TenantId): Duration? {
        val end = until[tenant] ?: return null
        val left = Duration.between(clock.instant(), end)
        if (left.isNegative || left.isZero) {
            until.remove(tenant, end)
            return null
        }
        return left
    }

    /** The service answered [tenant] with 429: wait [retryAfter], bounded. Never shortens a longer wait already set. */
    fun limited(tenant: TenantId, retryAfter: Duration?): Duration {
        val wait = (retryAfter?.takeIf { !it.isNegative && !it.isZero } ?: DEFAULT).coerceAtMost(MAX)
        val end = clock.instant().plus(wait)
        until.merge(tenant, end) { old, new -> maxOf(old, new) }
        return wait
    }

    companion object {
        val DEFAULT: Duration = Duration.ofSeconds(30)
        val MAX: Duration = Duration.ofMinutes(10)
    }
}
