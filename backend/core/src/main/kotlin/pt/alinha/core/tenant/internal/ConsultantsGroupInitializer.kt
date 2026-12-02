package pt.alinha.core.tenant.internal

import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component

/**
 * Makes sure the consultants group exists once the app is up (#212), instead of a manual step on the production realm.
 * Best effort: with the identity provider down, startup goes on and the next consultant listing creates the group.
 */
@Component
internal class ConsultantsGroupInitializer(
    private val directory: KeycloakIdentityDirectory,
    private val properties: IdentityProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @EventListener(ApplicationReadyEvent::class)
    fun onReady() {
        // No admin credentials (tests, a frontend-only run): nothing to check against.
        if (properties.clientSecret.isBlank()) return
        try {
            directory.ensureConsultantsGroup()
        } catch (e: Exception) {
            log.warn("Could not check the '{}' group in the identity provider: {}", properties.consultantsGroup, e.message)
        }
    }
}
