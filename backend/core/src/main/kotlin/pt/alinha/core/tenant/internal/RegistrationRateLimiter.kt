package pt.alinha.core.tenant.internal

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.http.HttpStatus
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.stereotype.Component
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import pt.alinha.core.tenant.RejectedInput
import java.net.Inet6Address
import java.net.InetAddress
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

private val WINDOW: Duration = Duration.ofHours(1)
/** Sweep idle clients after this many calls, so the map cannot grow without bound. */
private const val SWEEP_EVERY = 1_000
/** The core's own refusals of the data: they leave the allowance, as a [RejectedInput] does. */
private val CORE_REFUSALS = setOf(HttpStatus.CONFLICT, HttpStatus.UNPROCESSABLE_CONTENT)

private const val DEFAULT_CEILING = 20
private const val CEILING_PER_ALLOWANCE = 4
/** One account's share of a ceiling: its refusals alone must not fill a ceiling that others behind its IP share. */
private const val ACCOUNT_SHARE_DIVISOR = 2
/** The invitation ceiling per IP, in ceilings: far above what one office accepts in an hour. */
private const val CEILINGS_PER_INVITATION_IP = 5

internal const val TOO_MANY_REGISTRATIONS = "TOO_MANY_REGISTRATIONS"

/** Limits per client of self-registration and invitation acceptance (ADR 0004). */
@ConfigurationProperties("alinha.provisioning")
data class ProvisioningProperties(
    /** The allowance per hour: per account and IP to register, per account to accept an invitation. */
    val maxPerClientPerHour: Int = 5,
    /**
     * The ceiling per hour and IP to register, refused data included. Unset, 20, or four times a raised allowance, so
     * raising the allowance alone is enough.
     */
    val ceilingPerHour: Int? = null,
    /**
     * The ceiling per hour and account, refused data included, to register (across IPs) and to accept an invitation.
     * Unset, half of [ceiling] (10), so one account cannot fill a ceiling shared by an IP on its own.
     */
    val accountCeilingPerHour: Int? = null,
    /** The ceiling per hour and IP to accept invitations, whatever the accounts. Unset, five times [ceiling] (100). */
    val invitationIpCeilingPerHour: Int? = null,
) {
    val ceiling: Int get() = ceilingPerHour ?: maxOf(DEFAULT_CEILING, maxPerClientPerHour * CEILING_PER_ALLOWANCE)
    val accountCeiling: Int get() = accountCeilingPerHour ?: maxOf(1, ceiling / ACCOUNT_SHARE_DIVISOR)
    val invitationIpCeiling: Int get() = invitationIpCeilingPerHour ?: ceiling * CEILINGS_PER_INVITATION_IP
}

/** One counter of attempts: whose they are ([key]) and how many fit in the hour. */
private data class Quota(val key: String, val max: Int)

/** The limits of one attempt: the [allowance], and the [ceilings] that refused data still counts toward. */
private data class Quotas(val allowance: Quota, val ceilings: List<Quota>)

/** What is being limited, and so who counts as one client (alinha#220). */
internal enum class LimitedAction {
    /** Registering an organization: per account and IP, so one office behind one IP does not share an allowance. */
    REGISTRATION,
    /** Accepting an invitation: per account, so colleagues accepting theirs from the same office never block each other. */
    INVITATION,
}

/**
 * Hourly limits (ADR 0004). The allowance, [ProvisioningProperties.maxPerClientPerHour] for each client
 * ([LimitedAction] says which). And the higher ceilings, which refused data does not escape:
 * [ProvisioningProperties.accountCeiling] per account for each action, [ProvisioningProperties.ceiling] per IP to
 * register and [ProvisioningProperties.invitationIpCeiling] per IP for invitations, so many accounts from one IP cannot
 * keep guessing tokens or taking the provisioning slots. One registration at a time per account is
 * [TenantProvisioner]'s job. The IP is the request's remote address; with
 * `server.forward-headers-strategy: native` Tomcat replaces it with `X-Forwarded-For` only when the request comes from
 * an internal proxy (the BFF), so a client cannot choose its own.
 *
 * In memory: enough for a single instance. Several instances need a shared limit (Redis, in the BFF: #14).
 * Calls outside an HTTP request (tests, jobs) are not limited.
 */
@Component
@EnableConfigurationProperties(ProvisioningProperties::class)
class RegistrationRateLimiter internal constructor(
    private val properties: ProvisioningProperties,
    private val clock: Clock,
) {
    @Autowired constructor(properties: ProvisioningProperties) : this(properties, Clock.systemUTC())

    private val attempts = ConcurrentHashMap<String, List<Instant>>()
    private val calls = AtomicInteger()

    /**
     * Runs [block] if [account] may start [action] now; otherwise throws 429 `TOO_MANY_REGISTRATIONS` (the contract's
     * code for both actions, so its messages name neither) with `Retry-After`: the time until all its limits have room
     * again.
     *
     * An attempt the platform could not serve (the core's 503 `REGISTRATION_BUSY`, `IDENTITY_UNAVAILABLE`) is given
     * back to all of them, so a client following `Retry-After` through an outage keeps them. A refusal of what the person
     * sent (a [RejectedInput], or the core's own 409 and 422) is given back to the allowance only, so correcting a form
     * does not lock anyone out, but it still counts toward the ceilings. Everything else counts, including any other
     * exception from [block], whatever its status.
     */
    internal fun <T> limit(action: LimitedAction, account: String, block: () -> T): T {
        val ip = currentClient() ?: return block()
        val (allowance, ceilings) = quotas(action, account, ip)
        val all = listOf(allowance) + ceilings
        val attempt = clock.instant()
        take(all, attempt)?.let { throw tooMany(it) }
        try {
            return block()
        } catch (e: Exception) {
            if (isOutage(e)) {
                all.forEach { giveBack(it.key, attempt) }
            } else if (isRefusal(e)) {
                giveBack(allowance.key, attempt)
            }
            throw e
        }
    }

    private fun quotas(action: LimitedAction, account: String, ip: String): Quotas = when (action) {
        LimitedAction.REGISTRATION -> Quotas(
            Quota("registration|$account|$ip", properties.maxPerClientPerHour),
            listOf(
                Quota("registration-account|$account", properties.accountCeiling),
                Quota("registration-ceiling|$ip", properties.ceiling),
            ),
        )
        LimitedAction.INVITATION -> Quotas(
            Quota("invitation|$account", properties.maxPerClientPerHour),
            listOf(
                Quota("invitation-account|$account", properties.accountCeiling),
                Quota("invitation-ip|$ip", properties.invitationIpCeiling),
            ),
        )
    }

    /** [RegistrationProblem] is internal to the core, so caller code cannot give itself a free attempt with a status. */
    private fun isOutage(e: Exception) = e is RegistrationProblem && e.statusCode == HttpStatus.SERVICE_UNAVAILABLE

    private fun isRefusal(e: Exception) = e is RejectedInput || (e is RegistrationProblem && e.statusCode in CORE_REFUSALS)

    /**
     * Records the attempt in every quota, or in none: then returns how long until all of them have room. One at a time,
     * so no attempt sees another's on a shared quota between recording it and giving it back.
     */
    @Synchronized
    private fun take(quotas: List<Quota>, now: Instant): Duration? {
        val results = quotas.map { it to record(it, now) }
        val wait = results.mapNotNull { (_, wait) -> wait }.maxOrNull() ?: return null
        results.filter { (_, refused) -> refused == null }.forEach { (quota, _) -> giveBack(quota.key, now) }
        return wait
    }

    private fun giveBack(client: String, attempt: Instant) {
        attempts.computeIfPresent(client) { _, times ->
            val index = times.indexOf(attempt)
            if (index < 0) times else (times.take(index) + times.drop(index + 1)).ifEmpty { null }
        }
    }

    private fun tooMany(retryAfter: Duration) = RegistrationProblem(
        HttpStatus.TOO_MANY_REQUESTS, "Too many attempts from this client", TOO_MANY_REGISTRATIONS, retryAfter,
    )

    /** Records an attempt and returns null, or, over the limit, how long until the quota has room again. */
    private fun record(quota: Quota, now: Instant): Duration? {
        val since = now.minus(WINDOW)
        var wait: Duration? = null
        attempts.compute(quota.key) { _, previous ->
            val recent = previous.orEmpty().filter { it.isAfter(since) }
            if (recent.size < quota.max) {
                recent + now
            } else {
                wait = recent.minOrNull()?.let { Duration.between(now, it.plus(WINDOW)) } ?: WINDOW
                recent
            }
        }
        if (calls.incrementAndGet() % SWEEP_EVERY == 0) sweep(since)
        return wait
    }

    private fun sweep(since: Instant) {
        attempts.entries.removeIf { (_, times) -> times.none { it.isAfter(since) } }
    }

    private fun currentClient(): String? =
        (RequestContextHolder.getRequestAttributes() as? ServletRequestAttributes)?.request?.remoteAddr?.let(::clientKey)
}

private const val OCTET = "(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])"
private val IPV4_LITERAL = Regex("^$OCTET(\\.$OCTET){3}$")
/** Hex groups and colons, optionally ending in a dotted IPv4 address; must contain a colon. */
private val IPV6_LITERAL = Regex("^(?=.*:)[0-9a-fA-F:]+(:$OCTET(\\.$OCTET){3})?$")
private const val IPV6_PREFIX_BYTES = 8

/**
 * The key a client is limited by: an IPv4 address as is (IPv4-mapped IPv6 included), an IPv6 address by its /64,
 * since one subscriber usually gets a whole /64 and could otherwise rotate addresses freely. Anything that is not a
 * strict IP literal is kept as is and never resolved, so a name never triggers a DNS lookup.
 */
internal fun clientKey(address: String): String {
    if (IPV4_LITERAL.matches(address)) return address
    if (!IPV6_LITERAL.matches(address)) return address
    // A string with a colon is only ever parsed as an IPv6 literal, never looked up.
    val ip = runCatching { InetAddress.getByName(address) }.getOrNull() ?: return address
    if (ip !is Inet6Address) return ip.hostAddress
    return "v6:" + ip.address.take(IPV6_PREFIX_BYTES).joinToString("") { "%02x".format(it) } + "/64"
}
