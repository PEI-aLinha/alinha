package pt.alinha.core.tenant.internal

import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.stereotype.Component

/**
 * `consultantsGroup` in `/actuator/health` (#212): what the last [ConsultantsGroupInitializer] check saw, so asking
 * never calls the identity provider. `DOWN` only when the provider answered that the group is missing and it could not
 * be created; `UNKNOWN` before the first check, without admin credentials, or when the check failed otherwise.
 *
 * It is left out of the `runtime` health group, which the production healthcheck reads: a missing group needs someone's
 * attention, not a restart of the application.
 */
@Component("consultantsGroup")
internal class ConsultantsGroupHealth : HealthIndicator {
    @Volatile private var last: Health = Health.unknown().build()

    fun report(health: Health) {
        last = health
    }

    override fun health(): Health = last
}
