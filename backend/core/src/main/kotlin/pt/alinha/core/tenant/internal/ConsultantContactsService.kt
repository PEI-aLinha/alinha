package pt.alinha.core.tenant.internal

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** How long one listing of the consultants group serves every tenant's contacts. */
internal val CONSULTANT_ROSTER_TTL: Duration = Duration.ofMinutes(1)

/**
 * [ConsultantContacts] over the consultants group of the identity provider ([ConsultantIdentity]).
 *
 * The listing is the whole group, whatever the tenant, so it is shared for [CONSULTANT_ROSTER_TTL]: a burst of events
 * reads the directory once. A listing with nobody for the tenant is read again at once, so a consultant who has just
 * been assigned is not missed. Other changes (an e-mail, a consultant moved or disabled by an admin) take up to the
 * TTL to show. [ConsultantAssigner] does not use this: it needs the current group.
 */
@Component
class ConsultantContactsService internal constructor(
    private val tenants: TenantContext,
    private val identity: ConsultantIdentity,
    private val clock: Clock,
) : ConsultantContacts {

    @Autowired
    constructor(tenants: TenantContext, identity: ConsultantIdentity) : this(tenants, identity, Clock.systemUTC())

    private data class Roster(val consultants: List<Consultant>, val expiresAt: Instant)

    @Volatile private var cached: Roster? = null

    override fun consultantEmails(): Map<String, String> {
        val tenant = tenants.current()
        return consultantsOf(tenant)
            .mapNotNull { consultant -> consultant.email?.let { consultant.subject to it } }
            .toMap()
    }

    private fun consultantsOf(tenant: TenantId): List<Consultant> {
        val fresh = cached?.takeIf { clock.instant().isBefore(it.expiresAt) }
        val known = fresh?.consultants.orEmpty().filter { tenant in it.tenants }
        return known.ifEmpty { list().filter { tenant in it.tenants } }
    }

    /** Reads the group and keeps it; a failure propagates and keeps nothing. */
    private fun list(): List<Consultant> {
        // The age counts from before the call, so a slow listing is not served for longer.
        val expiresAt = clock.instant().plus(CONSULTANT_ROSTER_TTL)
        val consultants = identity.consultants()
        cached = Roster(consultants, expiresAt)
        return consultants
    }
}
