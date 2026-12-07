package pt.alinha.core.tenant.internal

import org.springframework.stereotype.Component
import pt.alinha.core.identity.internal.ExpiringCache
import pt.alinha.core.tenant.ConsultantContact
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Duration

/** Short: a group change made in Keycloak's console, not through the platform, shows within half a minute. */
private val CONSULTANTS_TTL: Duration = Duration.ofSeconds(30)

/** Organizations whose consultant list is kept at most. */
private const val CONSULTANTS_CACHE_MAX = 1_000

/**
 * [ConsultantContacts] over the consultants group of the identity provider ([ConsultantIdentity]), kept per tenant
 * for a short time: the assistant asks on every question (#279 review) and the group listing is an identity provider
 * call.
 */
@Component
class ConsultantContactsService(
    private val tenants: TenantContext,
    private val identity: ConsultantIdentity,
    clock: Clock = Clock.systemUTC(),
) : ConsultantContacts {

    private val cache =
        ExpiringCache<TenantId, List<ConsultantContact>>(CONSULTANTS_TTL, CONSULTANTS_CACHE_MAX, clock)

    override fun consultantEmails(): Map<String, String> =
        consultants().mapNotNull { consultant -> consultant.email?.let { consultant.subject to it } }.toMap()

    override fun consultants(): List<ConsultantContact> {
        val tenant = tenants.current()
        return cache.getOrPut(tenant) {
            identity.consultants()
                .filter { tenant in it.tenants }
                .map { ConsultantContact(it.subject, it.email, it.emergencyPhone) }
        }
    }

    /** Drops [tenant]'s list: called when this platform changes who holds the organization. */
    fun evict(tenant: TenantId) = cache.invalidate(tenant)
}
