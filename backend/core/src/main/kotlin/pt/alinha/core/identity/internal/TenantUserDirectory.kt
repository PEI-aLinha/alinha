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

internal const val SYSTEM_NAME = "Sistema"
internal const val REMOVED_NAME = "Utilizador removido"
internal const val UNNAMED = "Utilizador sem nome"

/** Short: a renamed or deleted account shows its new state within a minute. */
private val CACHE_TTL: Duration = Duration.ofSeconds(60)

/** Accounts kept at most; far above the people a few hundred organizations see on screen at once. */
private const val CACHE_MAX = 5_000

/**
 * Upper bound for the identity provider calls of one batch, checked before each uncached lookup: the worst case is
 * this plus one call (connect + read timeouts, about 5 s), instead of [MAX_SUBJECTS] calls in a row.
 */
private val BATCH_DEADLINE: Duration = Duration.ofSeconds(5)

private val log = LoggerFactory.getLogger(TenantUserDirectory::class.java)

/**
 * [UserDirectory] on the identity provider's accounts, cached by subject for [CACHE_TTL]. The cache holds accounts,
 * not answers: whether a subject is related to the current tenant is decided again on every call, from the account's
 * organizations and the tenant's own data ([TenantRelations]), so a cached account never leaks into another tenant.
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

    /** A cached lookup; [account] is null for a deleted account, which is cached too. */
    private data class Lookup(val account: DirectoryAccount?)

    override fun names(subjects: Collection<String>): Map<String, DisplayName> {
        val wanted = subjects.toSet()
        require(wanted.size <= MAX_SUBJECTS) { "At most $MAX_SUBJECTS subjects per call" }
        if (wanted.isEmpty()) return emptyMap()
        val tenant = tenants.current()
        val people = wanted - SYSTEM_SUBJECT
        val found = lookUp(people)
        val recorded = relations.related(tenant, people)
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

    /** Every subject's account, from the cache or the identity provider; a failure there is a 503 for the batch. */
    private fun lookUp(subjects: Set<String>): Map<String, DirectoryAccount?> {
        val deadline = clock.instant().plus(BATCH_DEADLINE)
        return try {
            subjects.associateWith { subject ->
                cache.getOrPut(subject) {
                    check(clock.instant().isBefore(deadline)) { "Looking up names exceeded $BATCH_DEADLINE" }
                    Lookup(accounts.account(subject))
                }.account
            }
        } catch (e: RuntimeException) {
            log.error("Identity provider failed while looking up {} names", subjects.size, e)
            throw RegistrationProblem(
                HttpStatus.SERVICE_UNAVAILABLE, "Identity provider unavailable", IDENTITY_UNAVAILABLE, IDENTITY_RETRY_AFTER, e,
            )
        }
    }
}
