package pt.alinha.core.identity.internal

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import pt.alinha.core.identity.DisplayName
import pt.alinha.core.identity.DisplayNameKind
import pt.alinha.core.identity.UserDirectory
import pt.alinha.core.identity.UserDirectory.Companion.MAX_SUBJECTS
import pt.alinha.core.identity.UserDirectory.Companion.SYSTEM_SUBJECT
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.internal.DirectoryAccount
import pt.alinha.core.tenant.internal.IDENTITY_RETRY_AFTER
import pt.alinha.core.tenant.internal.IDENTITY_UNAVAILABLE
import pt.alinha.core.tenant.internal.IdentityAccounts
import pt.alinha.core.tenant.internal.RegistrationProblem
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Duration
import java.time.Instant

internal const val SYSTEM_NAME = "Sistema"
internal const val REMOVED_NAME = "Utilizador removido"
internal const val UNNAMED = "Utilizador sem nome"

/** Short: a renamed or deleted account shows its new state within a minute. */
private val CACHE_TTL: Duration = Duration.ofSeconds(60)

/** Accounts kept at most; far above the people a few hundred organizations see on screen at once. */
private const val CACHE_MAX = 5_000

/**
 * Upper bound for the single-account lookups of one batch, checked before each uncached one: instead of
 * [MAX_SUBJECTS] calls in a row, at most this plus one call (connect + read timeouts, about 5 s) after the listing of
 * the organization's accounts, which has its own bound.
 */
private val BATCH_DEADLINE: Duration = Duration.ofSeconds(5)

private val log = LoggerFactory.getLogger(TenantUserDirectory::class.java)

/** Organizations whose account listing is kept at most. */
private const val ROSTER_CACHE_MAX = 1_000

/**
 * [UserDirectory] on the identity provider's accounts, cached for [CACHE_TTL]. Only subjects recorded in the tenant's
 * own data ([TenantRelations]) are looked up one by one. Any other subject is searched in the listing of the accounts
 * that are in the tenant now, so asking for ids of other organizations, or random ones, causes no call per id, fills
 * no cache and takes the same time whether the id exists or not.
 *
 * The cache holds accounts, not answers: whether a subject is related to the current tenant is decided again on every
 * call, so a cached account never leaks into another tenant.
 */
@Component
class TenantUserDirectory internal constructor(
    private val tenants: TenantContext,
    private val relations: TenantRelations,
    private val accounts: IdentityAccounts,
    private val clock: Clock,
) : UserDirectory {

    @Autowired
    constructor(tenants: TenantContext, relations: TenantRelations, accounts: IdentityAccounts) :
        this(tenants, relations, accounts, Clock.systemUTC())

    private val cache = ExpiringCache<String, Lookup>(CACHE_TTL, CACHE_MAX, clock)
    private val rosters = ExpiringCache<TenantId, Map<String, DirectoryAccount>>(CACHE_TTL, ROSTER_CACHE_MAX, clock)

    /** A cached lookup; [account] is null for a deleted account, which is cached too. */
    private data class Lookup(val account: DirectoryAccount?)

    override fun names(subjects: Collection<String>): Map<String, DisplayName> {
        val wanted = subjects.toSet()
        require(wanted.size <= MAX_SUBJECTS) { "At most $MAX_SUBJECTS subjects per call" }
        if (wanted.isEmpty()) return emptyMap()
        val tenant = tenants.current()
        val people = wanted - SYSTEM_SUBJECT
        val recorded = relations.related(tenant, people)
        val found = lookUp(tenant, recorded, people - recorded)
        return wanted.associateWith { subject ->
            when {
                subject == SYSTEM_SUBJECT -> DisplayName(SYSTEM_NAME, DisplayNameKind.SYSTEM)
                else -> displayName(found[subject], tenant, subject in recorded)
            }
        }
    }

    private fun displayName(account: DirectoryAccount?, tenant: TenantId, recorded: Boolean): DisplayName {
        if (account == null || !(recorded || account.tenantId == tenant || tenant in account.assignedTenants)) {
            return DisplayName(REMOVED_NAME, DisplayNameKind.REMOVED)
        }
        return DisplayName(account.name ?: UNNAMED, DisplayNameKind.PERSON)
    }

    /**
     * The accounts of the [recorded] subjects, one by one, and those of the [others] that are in the tenant now; from
     * the cache or the identity provider. A failure there is a 503 for the batch.
     */
    private fun lookUp(tenant: TenantId, recorded: Set<String>, others: Set<String>): Map<String, DirectoryAccount?> =
        try {
            val present = if (others.isEmpty()) emptyMap() else roster(tenant).filterKeys { it in others }
            val deadline = clock.instant().plus(BATCH_DEADLINE)
            present + recorded.associateWith { account(it, deadline) }
        } catch (e: RuntimeException) {
            log.error("Identity provider failed while looking up {} names", recorded.size + others.size, e)
            throw RegistrationProblem(
                HttpStatus.SERVICE_UNAVAILABLE, "Identity provider unavailable", IDENTITY_UNAVAILABLE, IDENTITY_RETRY_AFTER, e,
            )
        }

    private fun roster(tenant: TenantId): Map<String, DirectoryAccount> =
        rosters.getOrPut(tenant) { accounts.accountsIn(tenant).associateBy { it.subject } }

    private fun account(subject: String, deadline: Instant): DirectoryAccount? =
        cache.getOrPut(subject) {
            check(clock.instant().isBefore(deadline)) { "Looking up names exceeded $BATCH_DEADLINE" }
            Lookup(accounts.account(subject))
        }.account
}
