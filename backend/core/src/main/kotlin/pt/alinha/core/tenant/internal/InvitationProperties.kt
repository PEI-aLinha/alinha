package pt.alinha.core.tenant.internal

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/** Analyst invitations (ADR 0007). */
@ConfigurationProperties("alinha.invitations")
data class InvitationProperties(
    /** How long an invitation can be accepted. */
    val ttl: Duration = Duration.ofDays(7),
    /** Invitations one organization may try per hour, refused ones included. */
    val maxPerHour: Int = 20,
)
