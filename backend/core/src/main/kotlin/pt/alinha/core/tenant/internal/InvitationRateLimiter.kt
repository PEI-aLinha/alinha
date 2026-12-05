package pt.alinha.core.tenant.internal

import org.springframework.http.HttpStatus
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

private val INVITE_WINDOW: Duration = Duration.ofHours(1)

internal const val TOO_MANY_INVITATIONS = "TOO_MANY_INVITATIONS"

/**
 * At most [maxPerHour] invitations an hour for each organization, refused ones included: the answer to an invite says
 * whether an email has an account elsewhere, so it must not be scriptable, and each refusal writes to the audit trail
 * (ADR 0007). In memory, per instance, like [RegistrationRateLimiter] (#14).
 */
internal class InvitationRateLimiter(
    private val maxPerHour: Int,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val attempts = ConcurrentHashMap<TenantId, List<Instant>>()

    /** Counts one attempt of [tenant], or throws 429 `TOO_MANY_INVITATIONS` with `Retry-After`. */
    fun take(tenant: TenantId) {
        val now = clock.instant()
        var wait: Duration? = null
        attempts.compute(tenant) { _, previous ->
            val recent = previous.orEmpty().filter { it.isAfter(now.minus(INVITE_WINDOW)) }
            if (recent.size < maxPerHour) {
                recent + now
            } else {
                wait = recent.minOrNull()?.let { Duration.between(now, it.plus(INVITE_WINDOW)) } ?: INVITE_WINDOW
                recent
            }
        }
        wait?.let {
            throw RegistrationProblem(HttpStatus.TOO_MANY_REQUESTS, "Too many invitations", TOO_MANY_INVITATIONS, it)
        }
    }
}
