package pt.alinha.core.tenant.internal

import com.fasterxml.jackson.annotation.JsonProperty
import io.micrometer.observation.ObservationRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import org.springframework.web.client.body
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

private const val DEFAULT_ROLES = "default-roles-"
private const val RESPONSIBLE_ROLE = "responsible"
private const val REGISTRANT_ROLE = "registrant"
private const val CONSULTANT_ROLE = "consultant"
private val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(2)
private val READ_TIMEOUT: Duration = Duration.ofSeconds(3)
/**
 * Upper bound for one assignment; it runs inside the provisioning transaction (ADR 0004). Checked before each call,
 * so the worst case is this plus one call (connect + read timeouts), about 15 s.
 */
private val ASSIGN_DEADLINE: Duration = Duration.ofSeconds(10)
/**
 * Upper bound for undoing a failed assignment. It runs after the rollback but before the transaction releases its
 * connection and provisioning slot, so it is kept short: at most this plus one call, about 10 s.
 */
private val REVOKE_DEADLINE: Duration = Duration.ofSeconds(5)
/**
 * Upper bound for listing the consultants or assigning one an organization (FR04). These run in an event listener's
 * transaction, not in a user's request, so the bound only keeps a stuck identity provider from holding the connection.
 */
private val CONSULTANT_DEADLINE: Duration = Duration.ofSeconds(10)

/** Upper bound for listing the accounts of one organization, to show people's names in a user's request (#204). */
private val ROSTER_DEADLINE: Duration = Duration.ofSeconds(5)

/** Writes of a consultant's `tenants` before an assignment gives up, when another write keeps replacing it. */
internal const val ASSIGN_ATTEMPTS = 2

private val log = LoggerFactory.getLogger(KeycloakIdentityDirectory::class.java)
/** Page size when reading the consultants group; the Admin API returns at most this many members per call. */
private const val MEMBERS_PAGE = 100
/** Upper bound of [KeycloakIdentityDirectory.members]: far above an SME's team, low enough to keep the call small. */
internal const val MAX_MEMBERS = 200
/** Consultant account attribute with the phone a client calls in an emergency (FR34); admin-only in the user profile. */
internal const val EMERGENCY_PHONE_ATTRIBUTE = "emergency_phone"
/**
 * A phone number once spaces are dropped: an optional `+` and 9 to 15 digits (E.164). The realm's user-profile
 * validator for `emergency_phone` (deploy/keycloak/alinha-realm.json) counts digits the same way.
 */
private val PHONE = Regex("^\\+?[0-9]{9,15}$")
/** Any space, NBSP included, which an admin may paste between the digits. */
private val SPACES = Regex("[\\s\\p{Z}]+")
/** Renew the service-account token this long before it expires. */
private val TOKEN_MARGIN: Duration = Duration.ofSeconds(10)

/** One realm role as the Admin REST API returns it; the id is needed to map or unmap it. */
data class RoleRepresentation(val id: String, val name: String)

private data class AccessToken(
    @param:JsonProperty("access_token") val accessToken: String,
    @param:JsonProperty("expires_in") val expiresIn: Long = 0,
)

private data class CachedToken(val value: String, val renewAt: Instant)

/** The identity provider answered that it has no consultants group, and there is still none after trying to create it. */
internal class ConsultantsGroupMissingException(group: String, reason: String, cause: Throwable? = null) :
    IllegalStateException("Group '$group' is missing in the identity provider: it $reason", cause)

/** A group as the Admin REST API returns it. `path` tells a top-level group from a subgroup of the same name. */
private data class GroupRepresentation(val id: String, val name: String, val path: String? = null)

/**
 * [IdentityDirectory] and [ConsultantIdentity] on the Keycloak Admin REST API, with the `alinha-provisioner` service account
 * (client credentials). The Keycloak user id is the token's `sub`.
 *
 * A self-registered account gets `registrant` through the realm's default composite role. Assigning a tenant removes
 * that composite mapping, after mapping its other roles (`offline_access`, `uma_authorization`) directly, so only
 * `registrant` goes away and offline sessions keep working. The whole user representation is read and written back, because a partial
 * `PUT` would fail the realm's user profile validation.
 *
 * Consultants are the members of the [IdentityProperties.consultantsGroup] group, which grants the `consultant` role.
 * A group, not the role itself, because listing a role's users needs `view-realm`, which the service account does not
 * have; reading a group's members only needs the `view-users` it already has.
 *
 * Provisioning calls this inside its database transaction, so the calls are kept short: the service-account
 * token is cached until shortly before it expires, and every call has a connect and read timeout.
 */
@Component
@EnableConfigurationProperties(IdentityProperties::class)
class KeycloakIdentityDirectory internal constructor(
    private val properties: IdentityProperties,
    restClientBuilder: RestClient.Builder,
    private val clock: Clock = Clock.systemUTC(),
) : IdentityDirectory, ConsultantIdentity, IdentityMembership, IdentityAccounts {

    @Volatile private var cached: CachedToken? = null

    /** With the application's observation registry, so the calls get `http.client.requests` metrics and traces. */
    @Autowired
    constructor(properties: IdentityProperties, observations: ObjectProvider<ObservationRegistry>) : this(
        properties,
        RestClient.builder()
            .requestFactory(
                SimpleClientHttpRequestFactory().apply {
                    setConnectTimeout(CONNECT_TIMEOUT)
                    setReadTimeout(READ_TIMEOUT)
                },
            )
            .observationRegistry(observations.getIfAvailable { ObservationRegistry.NOOP }),
    )

    private val http = restClientBuilder.baseUrl(properties.baseUrl.trimEnd('/')).build()
    private val users = "/admin/realms/${properties.realm}/users"

    override fun assignTenant(subject: String, tenantId: TenantId) = assign(subject, tenantId, RESPONSIBLE_ROLE)

    override fun revokeTenant(subject: String, tenantId: TenantId) = revoke(subject, tenantId, RESPONSIBLE_ROLE)

    override fun joinTenant(subject: String, tenantId: TenantId, role: String) = assign(subject, tenantId, role)

    override fun leaveTenant(subject: String, tenantId: TenantId, role: String) = revoke(subject, tenantId, role)

    /**
     * Accounts whose `tenant_id` attribute is [tenantId], with their realm roles. One call for the users plus one
     * per user for the roles: an organization has a handful of members, at most [MAX_MEMBERS].
     */
    override fun members(tenantId: TenantId): List<DirectoryMember> {
        var result: List<DirectoryMember> = emptyList()
        forgettingRejectedToken {
            val token = token()
            result = usersOfTenant(token, tenantId)
                .map { user ->
                    val id = user["id"] as String
                    DirectoryMember(
                        subject = id,
                        email = user["email"] as String?,
                        name = nameOf(user),
                        roles = mappedRealmRoles(token, id).map { it.name }.toSet(),
                    )
                }
        }
        return result
    }

    /** Accounts whose `tenant_id` attribute is [tenantId]; one call, at most [MAX_MEMBERS]. */
    private fun usersOfTenant(token: String, tenantId: TenantId): List<Map<String, Any?>> =
        http.get()
            .uri { it.path(users).queryParam("q", "$TENANT_CLAIM:${tenantId.value}").queryParam("exact", true)
                .queryParam("briefRepresentation", false).queryParam("max", MAX_MEMBERS).build() }
            .headers { it.setBearerAuth(token) }.retrieve()
            .body<List<Map<String, Any?>>>().orEmpty()
            // Keycloak's attribute search is a filter we do not control: check the attribute ourselves.
            .filter { user -> attributesOf(user)[TENANT_CLAIM].orEmpty().any { it.equals(tenantId.value.toString(), true) } }

    /** The organization's users, one call, and the consultants group's members, filtered by their `tenants`. */
    override fun accountsIn(tenantId: TenantId): List<DirectoryAccount> = forgettingRejectedToken {
        val deadline = Deadline(ROSTER_DEADLINE, "organization listing")
        val token = deadline.step { token() }
        val users = deadline.step { usersOfTenant(token, tenantId) }
        // A realm without the group (a misconfiguration that stops assignments) still names the organization's users.
        val consultants = findConsultantsGroup(token, deadline)?.let { groupMembers(token, it, deadline) }.orEmpty()
            .filter { tenantId in tenantsOf(attributesOf(it)) }
        (users + consultants).map { accountOf(it["id"] as String, it) }.distinctBy { it.subject }
    }

    private fun accountOf(subject: String, user: Map<String, Any?>): DirectoryAccount {
        val attributes = attributesOf(user)
        return DirectoryAccount(
            subject = subject,
            name = nameOf(user),
            tenantId = attributes[TENANT_CLAIM].orEmpty().firstNotNullOfOrNull(::tenantIdOrNull),
            assignedTenants = tenantsOf(attributes),
        )
    }

    /** One call, no deadline of its own: the caller bounds a batch ([pt.alinha.core.identity.UserDirectory]). */
    override fun account(subject: String): DirectoryAccount? = forgettingRejectedToken {
        val token = token()
        val user = try {
            readUser(token, subject)
        } catch (_: HttpClientErrorException.NotFound) {
            return@forgettingRejectedToken null
        }
        accountOf(subject, user)
    }

    /**
     * The account with this exact email (Keycloak's `email` search also matches by prefix), with its organization.
     * Its groups are only read when it has no organization: a consultant has none of its own.
     */
    override fun accountByEmail(email: String): InviteeAccount? = forgettingRejectedToken {
        val token = token()
        val user = http.get()
            .uri { it.path(users).queryParam("email", email).queryParam("exact", true)
                .queryParam("briefRepresentation", false).build() }
            .headers { it.setBearerAuth(token) }.retrieve()
            .body<List<Map<String, Any?>>>().orEmpty()
            .firstOrNull { (it["email"] as String?).equals(email, ignoreCase = true) }
            ?: return@forgettingRejectedToken null
        val id = user["id"] as String
        val tenant = attributesOf(user)[TENANT_CLAIM].orEmpty()
            .firstNotNullOfOrNull { runCatching { TenantId(UUID.fromString(it)) }.getOrNull() }
        InviteeAccount(id, tenant, consultant = tenant == null && inConsultantsGroup(token, id))
    }

    /** Signs the account out everywhere, so a removed member's refresh token stops working at once. */
    override fun endSessions(subject: String): Unit = forgettingRejectedToken {
        val token = token()
        http.post().uri("$users/{id}/logout", subject).headers { it.setBearerAuth(token) }.retrieve().toBodilessEntity()
        Unit
    }

    private fun assign(subject: String, tenantId: TenantId, role: String) = forgettingRejectedToken {
        val deadline = Deadline(ASSIGN_DEADLINE, "assignment")
        fun <T> step(call: () -> T): T = deadline.step(call)
        val token = step { token() }
        val user = step { readUser(token, subject) }
        step { writeUser(token, subject, user, attributesOf(user) + (TENANT_CLAIM to listOf(tenantId.value.toString()))) }
        val mapped = step { mappedRealmRoles(token, subject) }
        val toMap = buildList {
            if (mapped.none { it.name == role }) {
                val granted = step { availableRealmRoles(token, subject) }.filter { it.name == role }
                check(granted.isNotEmpty()) { "Realm role '$role' is missing" }
                addAll(granted)
            }
            if (mapped.any { it.name == defaultRoles() }) addAll(step { rolesKeptFromDefault(token, subject, mapped) })
        }
        step { mapRoles(token, subject, toMap) }
        step { unmapRoles(token, subject, mapped.filter { it.name == defaultRoles() }) }
    }

    override fun consultants(): List<Consultant> = forgettingRejectedToken {
        val deadline = Deadline(CONSULTANT_DEADLINE, "consultant listing")
        val token = deadline.step { token() }
        consultantMembers(token, deadline).map {
            Consultant(it.id, tenantsOf(it.attributes), it.email, emergencyPhoneOf(it.id, it.attributes))
        }
    }

    /**
     * Read-modify-write of the consultant's `tenants`: Keycloak has no version check on a user `PUT`, and the advisory
     * lock in [ConsultantAssigner] only orders this app's assignments. So the write is read back: when another write (an
     * admin, the provisioner) replaced the attribute in between and [tenantId] is missing, it is written again, up to
     * [ASSIGN_ATTEMPTS] times, and then fails so the transaction rolls back instead of recording an assignment the
     * consultant does not have.
     */
    override fun assign(subject: String, tenantId: TenantId) = forgettingRejectedToken {
        val deadline = Deadline(CONSULTANT_DEADLINE, "consultant assignment")
        val token = deadline.step { token() }
        repeat(ASSIGN_ATTEMPTS) { attempt ->
            val user = readConsultant(token, subject, deadline, checkGroup = attempt == 0)
            val attributes = attributesOf(user)
            val current = attributes[ASSIGNED_TENANTS_CLAIM].orEmpty()
            if (current.any { it.equals(tenantId.value.toString(), ignoreCase = true) }) return@forgettingRejectedToken
            if (attempt > 0) log.warn("The tenants of consultant {} changed while assigning {}; writing again", subject, tenantId.value)
            deadline.step {
                writeUser(token, subject, user, attributes + (ASSIGNED_TENANTS_CLAIM to current + tenantId.value.toString()))
            }
        }
        val written = attributesOf(readConsultant(token, subject, deadline, checkGroup = false))[ASSIGNED_TENANTS_CLAIM].orEmpty()
        check(written.any { it.equals(tenantId.value.toString(), ignoreCase = true) }) {
            "The tenants of consultant $subject kept changing while assigning ${tenantId.value}"
        }
    }

    /** The consultant's representation; [ConsultantNotEligibleException] when deleted, disabled or out of the group. */
    private fun readConsultant(token: String, subject: String, deadline: Deadline, checkGroup: Boolean): Map<String, Any?> {
        val user = try {
            deadline.step { readUser(token, subject) }
        } catch (_: HttpClientErrorException.NotFound) {
            // Deleted since the listing: the caller then tries another consultant.
            throw ConsultantNotEligibleException(subject)
        }
        if (user["enabled"] != true) throw ConsultantNotEligibleException(subject)
        // This account's groups, not the paged group listing: the caller has just listed the whole group.
        if (checkGroup && !deadline.step { inConsultantsGroup(token, subject) }) throw ConsultantNotEligibleException(subject)
        return user
    }

    private fun inConsultantsGroup(token: String, subject: String): Boolean {
        val name = properties.consultantsGroup
        return http.get().uri("$users/{id}/groups?search={name}&briefRepresentation=true", subject, name)
            .headers { it.setBearerAuth(token) }.retrieve().body<List<GroupRepresentation>>().orEmpty()
            .any { it.path == "/$name" }
    }

    private data class Member(val id: String, val attributes: Map<String, List<String>>, val email: String?)

    /**
     * Creates the consultants group when the realm lacks it, and grants it the `consultant` role when it lacks that.
     * `--import-realm` never updates an existing realm, so a production realm created before the group was added to
     * deploy/keycloak/alinha-realm.json has none (#212). Only [ConsultantsGroupInitializer] calls this: listing the
     * consultants never writes. Safe to repeat, and to run from two instances at once.
     */
    fun ensureConsultantsGroup(): Unit = forgettingRejectedToken {
        val deadline = Deadline(CONSULTANT_DEADLINE, "consultants group check")
        val token = deadline.step { token() }
        val groupId = findConsultantsGroup(token, deadline) ?: createConsultantsGroup(token, deadline)
        grantConsultantRole(token, groupId, deadline)
        if (groupMembers(token, groupId, deadline).isEmpty()) {
            log.warn(
                "The '{}' group has no enabled members, so new organizations get no consultant (deploy/DEPLOYMENT.md)",
                properties.consultantsGroup,
            )
        }
    }

    /** Enabled members of the consultants group. The group must exist: [ensureConsultantsGroup]. */
    private fun consultantMembers(token: String, deadline: Deadline): List<Member> {
        val groupId = findConsultantsGroup(token, deadline)
            ?: error("Group '${properties.consultantsGroup}' is missing in the identity provider")
        return groupMembers(token, groupId, deadline)
            .map { Member(it["id"] as String, attributesOf(it), (it["email"] as String?)?.takeIf { e -> e.isNotBlank() }) }
    }

    /** Enabled members of the group, every page. */
    private fun groupMembers(token: String, groupId: String, deadline: Deadline): List<Map<String, Any?>> {
        val members = mutableListOf<Map<String, Any?>>()
        do {
            val page = deadline.step {
                http.get()
                    .uri(
                        "/admin/realms/{realm}/groups/{id}/members?first={first}&max={max}&briefRepresentation=false",
                        properties.realm, groupId, members.size, MEMBERS_PAGE,
                    )
                    .headers { it.setBearerAuth(token) }.retrieve().body<List<Map<String, Any?>>>().orEmpty()
            }
            members += page
        } while (page.size == MEMBERS_PAGE)
        return members.filter { it["enabled"] == true }
    }

    /** The top-level consultants group's id, or null when the realm has none. */
    private fun findConsultantsGroup(token: String, deadline: Deadline): String? {
        val name = properties.consultantsGroup
        return deadline.step {
            http.get().uri("/admin/realms/{realm}/groups?search={name}&exact=true", properties.realm, name)
                .headers { it.setBearerAuth(token) }.retrieve().body<List<GroupRepresentation>>().orEmpty()
        }.firstOrNull { it.path == "/$name" }?.id
    }

    private fun createConsultantsGroup(token: String, deadline: Deadline): String {
        val name = properties.consultantsGroup
        try {
            deadline.step {
                http.post().uri("/admin/realms/{realm}/groups", properties.realm)
                    .headers { it.setBearerAuth(token) }
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(mapOf("name" to name))
                    .retrieve().toBodilessEntity()
            }
            log.warn("Created the missing '{}' group in the identity provider", name)
        } catch (_: HttpClientErrorException.Conflict) {
            // Another instance, or an admin, created it since the search.
            log.info("The '{}' group already exists in the identity provider", name)
        } catch (e: HttpClientErrorException) {
            if (e is HttpClientErrorException.Unauthorized) throw e // the token, not the group
            // The provider said there is no group, and refuses to create it.
            throw ConsultantsGroupMissingException(name, "could not be created", e)
        }
        return findConsultantsGroup(token, deadline)
            ?: throw ConsultantsGroupMissingException(name, "was created but could not be read back")
    }

    /** Also repairs a group left without the role, by an earlier failure here or by hand. */
    private fun grantConsultantRole(token: String, groupId: String, deadline: Deadline) {
        val mappings = "/admin/realms/{realm}/groups/{id}/role-mappings/realm"
        fun rolesAt(uri: String) = deadline.step {
            http.get().uri(uri, properties.realm, groupId).headers { it.setBearerAuth(token) }.retrieve()
                .body<List<RoleRepresentation>>().orEmpty()
        }
        if (rolesAt(mappings).any { it.name == CONSULTANT_ROLE }) return
        // The roles the group can get, as for users: the provisioner has manage-users, not view-realm.
        val role = rolesAt("$mappings/available").firstOrNull { it.name == CONSULTANT_ROLE }
            ?: error("Realm role '$CONSULTANT_ROLE' not found")
        deadline.step {
            http.post().uri(mappings, properties.realm, groupId)
                .headers { it.setBearerAuth(token) }
                .contentType(MediaType.APPLICATION_JSON)
                .body(listOf(role))
                .retrieve().toBodilessEntity()
        }
        log.warn("Granted the missing '{}' role to the '{}' group", CONSULTANT_ROLE, properties.consultantsGroup)
    }

    /** The `tenants` attribute as tenant ids. A value that is not a UUID is skipped, as token resolution does. */
    private fun tenantsOf(attributes: Map<String, List<String>>): Set<TenantId> =
        attributes[ASSIGNED_TENANTS_CLAIM].orEmpty().mapNotNull(::tenantIdOrNull).toSet()

    /**
     * The `emergency_phone` attribute without spaces, or null when it is missing or is not a phone number: a typo in
     * the admin console must not reach a client's e-mail as if it were a number to call.
     */
    private fun emergencyPhoneOf(subject: String, attributes: Map<String, List<String>>): String? {
        val raw = attributes[EMERGENCY_PHONE_ATTRIBUTE]?.firstOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val phone = raw.replace(SPACES, "")
        if (PHONE.matches(phone)) return phone
        // The subject only, never the value: an admin can find the typo without a phone number in the log.
        log.warn("Consultant {} has an emergency_phone that is not a phone number: left out of e-mails", subject)
        return null
    }

    private fun tenantIdOrNull(value: String): TenantId? = runCatching { TenantId(UUID.fromString(value)) }.getOrNull()

    /** First and last name, as the account shows them; null when both are empty. */
    private fun nameOf(user: Map<String, Any?>): String? =
        listOfNotNull(user["firstName"] as String?, user["lastName"] as String?).joinToString(" ").trim().ifBlank { null }

    /** The roles the account gets through the default composite, except `registrant`, that are not mapped directly. */
    private fun rolesKeptFromDefault(token: String, subject: String, mapped: List<RoleRepresentation>) =
        effectiveRealmRoles(token, subject).filter { role ->
            role.name != REGISTRANT_ROLE && role.name != defaultRoles() && mapped.none { it.id == role.id }
        }

    private fun revoke(subject: String, tenantId: TenantId, role: String) = forgettingRejectedToken {
        val deadline = Deadline(REVOKE_DEADLINE, "undo")
        fun <T> step(call: () -> T): T = deadline.step(call)
        val token = step { token() }
        val user = step { readUser(token, subject) }
        // Only undo our own assignment: if the attribute holds another tenant (or none), a later request already
        // owns the account, or the assignment never got this far. Roles follow the attribute, so leave them too.
        val own = attributesOf(user)[TENANT_CLAIM].orEmpty().any { it.equals(tenantId.value.toString(), ignoreCase = true) }
        if (!own) return@forgettingRejectedToken
        // Restore `registrant` first and drop the attribute last: a failure halfway leaves the attribute in place, so
        // a retry (or #92's reconciliation) still recognises the account, and it is never left without any role.
        // The roles mapped directly from the default composite stay: the composite grants them again anyway.
        val default = step { availableRealmRoles(token, subject) }.filter { it.name == defaultRoles() }
        step { mapRoles(token, subject, default) }
        val granted = step { mappedRealmRoles(token, subject) }.filter { it.name == role }
        step { unmapRoles(token, subject, granted) }
        step { writeUser(token, subject, user, attributesOf(user) - TENANT_CLAIM) }
    }

    /**
     * Runs each call only while [budget] has not run out, so the worst case is the budget plus one call. A step
     * must make exactly one HTTP call, or that bound (and `BUSY_RETRY_AFTER`, which relies on it) no longer holds.
     */
    private inner class Deadline(private val budget: Duration, private val what: String) {
        private val at = clock.instant().plus(budget)

        fun <T> step(call: () -> T): T {
            check(clock.instant().isBefore(at)) { "Identity $what exceeded $budget" }
            return call()
        }
    }

    /** A 401 means the cached token was revoked or the secret rotated: fetch a new one on the next call. */
    private fun <T> forgettingRejectedToken(block: () -> T): T {
        return try {
            block()
        } catch (e: HttpClientErrorException.Unauthorized) {
            cached = null
            throw e
        }
    }

    private fun defaultRoles() = DEFAULT_ROLES + properties.realm

    private fun token(): String {
        cached?.takeIf { clock.instant().isBefore(it.renewAt) }?.let { return it.value }
        check(properties.clientSecret.isNotBlank()) {
            "alinha.identity.client-secret is not set (OpenBao key identity.provisioner-secret)"
        }
        val form = LinkedMultiValueMap<String, String>().apply {
            add("grant_type", "client_credentials")
            add("client_id", properties.clientId)
            add("client_secret", properties.clientSecret)
        }
        val response = checkNotNull(
            http.post().uri("/realms/{realm}/protocol/openid-connect/token", properties.realm)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body<AccessToken>(),
        ) { "Empty token response from the identity provider" }
        val renewAt = clock.instant().plusSeconds(response.expiresIn).minus(TOKEN_MARGIN)
        cached = CachedToken(response.accessToken, renewAt)
        return response.accessToken
    }

    private fun readUser(token: String, subject: String): Map<String, Any?> = checkNotNull(
        http.get().uri("$users/{id}", subject).headers { it.setBearerAuth(token) }.retrieve()
            .body<Map<String, Any?>>(),
    ) { "Unknown account" }

    @Suppress("UNCHECKED_CAST")
    private fun attributesOf(user: Map<String, Any?>): Map<String, List<String>> =
        (user["attributes"] as? Map<String, List<String>>).orEmpty()

    /**
     * Writes back the whole representation read by [readUser]: Keycloak 26 refuses a partial `PUT`
     * (`error-user-attribute-required`). A profile change made between the read and this write (e.g. by an admin; users
     * have no account console, see deploy/keycloak/README.md) is overwritten. The window is two back-to-back calls, and
     * only right after registration.
     */
    private fun writeUser(token: String, subject: String, user: Map<String, Any?>, attributes: Map<String, List<String>>) {
        http.put().uri("$users/{id}", subject).headers { it.setBearerAuth(token) }
            .contentType(MediaType.APPLICATION_JSON)
            .body(user + ("attributes" to attributes))
            .retrieve().toBodilessEntity()
    }

    private fun mappedRealmRoles(token: String, subject: String): List<RoleRepresentation> =
        realmRoles(token, "$users/{id}/role-mappings/realm", subject)

    private fun availableRealmRoles(token: String, subject: String): List<RoleRepresentation> =
        realmRoles(token, "$users/{id}/role-mappings/realm/available", subject)

    /** Every realm role the account has, composites expanded. */
    private fun effectiveRealmRoles(token: String, subject: String): List<RoleRepresentation> =
        realmRoles(token, "$users/{id}/role-mappings/realm/composite", subject)

    private fun realmRoles(token: String, uri: String, subject: String): List<RoleRepresentation> =
        http.get().uri(uri, subject).headers { it.setBearerAuth(token) }.retrieve()
            .body<List<RoleRepresentation>>().orEmpty()

    private fun mapRoles(token: String, subject: String, roles: List<RoleRepresentation>) {
        if (roles.isEmpty()) return
        http.post().uri("$users/{id}/role-mappings/realm", subject).headers { it.setBearerAuth(token) }
            .contentType(MediaType.APPLICATION_JSON).body(roles).retrieve().toBodilessEntity()
    }

    private fun unmapRoles(token: String, subject: String, roles: List<RoleRepresentation>) {
        if (roles.isEmpty()) return
        http.method(HttpMethod.DELETE).uri("$users/{id}/role-mappings/realm", subject)
            .headers { it.setBearerAuth(token) }
            .contentType(MediaType.APPLICATION_JSON).body(roles).retrieve().toBodilessEntity()
    }
}
