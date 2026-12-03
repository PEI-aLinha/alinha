package pt.alinha.core.tenant.internal

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** How long one listing of the consultants group serves every tenant's contacts. */
internal val CONSULTANT_ROSTER_TTL: Duration = Duration.ofMinutes(1)

/**
 * [ConsultantContacts] over the consultants group of the identity provider ([ConsultantIdentity]).
 *
 * The listing is the whole group, whatever the tenant, so it is shared for [CONSULTANT_ROSTER_TTL], and only one is
 * read at a time: callers that arrive meanwhile wait for it. A listing with nobody for the tenant is read again, unless
 * it started after the call did, so a consultant who has just been assigned is not missed. There is deliberately no
 * minimum interval between those reads: it would answer "nobody" from a listing older than the assignment, and the
 * e-mail would be lost. Other changes (an e-mail, a consultant moved or disabled by an admin) take up to the TTL to
 * show. [ConsultantAssigner] does not use this: it needs the current group.
 */
@Component
class ConsultantContactsService internal constructor(
    private val tenants: TenantContext,
    private val identity: ConsultantIdentity,
    private val clock: Clock,
) : ConsultantContacts {

    @Autowired
    constructor(tenants: TenantContext, identity: ConsultantIdentity) : this(tenants, identity, Clock.systemUTC())

    /** [startedAs] orders listings against calls, which a clock cannot do reliably. */
    private data class Roster(val consultants: List<Consultant>, val expiresAt: Instant, val startedAs: Long)

    private val sequence = AtomicLong()
    private val listing = ReentrantLock()

    @Volatile private var cached: Roster? = null

    override fun consultantEmails(): Map<String, String> {
        val tenant = tenants.current()
        return consultantsOf(tenant)
            .mapNotNull { consultant -> consultant.email?.let { consultant.subject to it } }
            .toMap()
    }

    private fun consultantsOf(tenant: TenantId): List<Consultant> {
        val arrivedAs = sequence.incrementAndGet()
        return knownFor(tenant) ?: listing.withLock {
            // Another call may have listed while this one waited.
            knownFor(tenant)
                ?: cached?.takeIf { it.startedAs > arrivedAs }?.consultants?.of(tenant)
                ?: list().of(tenant)
        }
    }

    /** The tenant's consultants in the cached listing; null when it expired or has nobody for the tenant. */
    private fun knownFor(tenant: TenantId): List<Consultant>? =
        cached?.takeIf { clock.instant().isBefore(it.expiresAt) }?.consultants?.of(tenant)?.ifEmpty { null }

    private fun List<Consultant>.of(tenant: TenantId): List<Consultant> = filter { tenant in it.tenants }

    /** Reads the group and keeps it; a failure propagates and keeps nothing. Called holding [listing]. */
    private fun list(): List<Consultant> {
        // The age counts from before the call, so a slow listing is not served for longer.
        val expiresAt = clock.instant().plus(CONSULTANT_ROSTER_TTL)
        val startedAs = sequence.incrementAndGet()
        val consultants = identity.consultants()
        cached = Roster(consultants, expiresAt, startedAs)
        return consultants
    }
}
