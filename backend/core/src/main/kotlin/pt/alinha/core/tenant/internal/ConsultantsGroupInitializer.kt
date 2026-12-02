package pt.alinha.core.tenant.internal

import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * Keeps the consultants group in place (#212), instead of a manual step on the production realm: checked right after
 * start-up and then every `alinha.identity.consultants-group-check`, on a scheduler thread, so a slow identity provider
 * delays neither readiness nor a request. A failed check is logged and tried again at the next one.
 */
@Component
internal class ConsultantsGroupInitializer(
    private val directory: KeycloakIdentityDirectory,
    private val properties: IdentityProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${alinha.identity.consultants-group-check:5m}")
    fun check() {
        // No admin credentials (tests, a frontend-only run): nothing to check against.
        if (properties.clientSecret.isBlank()) return
        try {
            directory.ensureConsultantsGroup()
        } catch (e: Exception) {
            log.error(
                "Could not check the '{}' group in the identity provider: consultant assignment may fail until it is fixed",
                properties.consultantsGroup, e,
            )
        }
    }
}
