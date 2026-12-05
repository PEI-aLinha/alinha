package pt.alinha.core.tenant.internal

import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.Authentication
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.web.server.ResponseStatusException
import pt.alinha.core.web.internal.CODE_PROPERTY
import pt.alinha.core.web.internal.CodedAccessDeniedException
import pt.alinha.core.web.internal.CoreProblemCodes
import pt.alinha.pluginapi.TenantId
import java.util.UUID

internal const val TENANT_HEADER = "X-Alinha-Tenant"
internal const val TENANT_CLAIM = "tenant_id"
internal const val ASSIGNED_TENANTS_CLAIM = "tenants"
private const val CONSULTANT_AUTHORITY = "ROLE_consultant"

private val log = LoggerFactory.getLogger("pt.alinha.core.tenant.internal.TenantResolution")

/**
 * Client error (400), as opposed to a denial (403). [detail] is shown to the user; the body carries
 * `INVALID_TENANT_HEADER`, so a plugin advice that returns `e.body` keeps the code.
 */
internal class TenantNotSelectedException(detail: String) : ResponseStatusException(HttpStatus.BAD_REQUEST, detail) {
    init {
        body.setProperty(CODE_PROPERTY, CoreProblemCodes.INVALID_TENANT_HEADER)
    }
}

/** A token that may not act on the requested organization (RNF03): 403 `TENANT_FORBIDDEN`. */
internal class TenantForbiddenException(message: String) :
    CodedAccessDeniedException(message, CoreProblemCodes.TENANT_FORBIDDEN, TENANT_FORBIDDEN_DETAIL)

private const val TENANT_FORBIDDEN_DETAIL = "Não tem acesso a esta organização."
private const val INVALID_TENANT_DETAIL = "A organização escolhida não é válida. Escolha-a de novo na lista."
private const val NO_TENANT_SELECTED_DETAIL = "Escolha primeiro a organização com que quer trabalhar."

/**
 * A token with the `consultant` role always follows the consultant rules, even if it also carries a client role
 * and `tenant_id`: the header is required and must be an assigned organization; `tenant_id` is ignored.
 */
internal fun resolveTenant(authentication: Authentication?, header: String?): TenantId {
    val auth = authentication as? JwtAuthenticationToken
        ?: throw AccessDeniedException("A tenant needs an authenticated token")
    // A blank header counts as absent: the BFF may forward an empty X-Alinha-Tenant for client users.
    val selected = header?.takeIf { it.isNotBlank() }
        ?.let { parseTenant(it) ?: throw TenantNotSelectedException(INVALID_TENANT_DETAIL) }
    val isConsultant = auth.authorities.any { it.authority == CONSULTANT_AUTHORITY }
    return if (isConsultant) consultantTenant(auth.token, selected) else clientTenant(auth.token, selected)
}

/**
 * The organizations this token may act on, in claim order. Used by `/internal/me` so the BFF never has to parse
 * tenant claims from a token it cannot validate (the ID token is stale after a refresh).
 */
internal fun validatedTenantIds(authentication: Authentication?): List<TenantId> {
    val auth = authentication as? JwtAuthenticationToken ?: return emptyList()
    return if (auth.authorities.any { it.authority == CONSULTANT_AUTHORITY }) {
        assignedTenants(auth.token)
    } else {
        listOfNotNull(auth.token.getClaimAsString(TENANT_CLAIM)?.let(::parseTenant))
    }
}

/** The `tenants` claim of a consultant's token; empty for any other token, or none. */
internal fun consultantTenantIds(authentication: Authentication?): Set<TenantId> {
    val auth = authentication as? JwtAuthenticationToken ?: return emptySet()
    if (auth.authorities.none { it.authority == CONSULTANT_AUTHORITY }) return emptySet()
    return assignedTenants(auth.token).toSet()
}

private fun consultantTenant(token: Jwt, selected: TenantId?): TenantId {
    val tenant = selected
        ?: throw TenantNotSelectedException(NO_TENANT_SELECTED_DETAIL) // consultants must send $TENANT_HEADER
    val assigned = assignedTenants(token)
    if (tenant !in assigned) throw TenantForbiddenException("Organization not assigned to this consultant")
    return tenant
}

/**
 * Entries that are not UUIDs are ignored (safe: fewer organizations). Only their count is logged, enough to expose
 * a Keycloak mapper misconfiguration without putting identity data in the logs.
 */
private fun assignedTenants(token: Jwt): List<TenantId> {
    val raw = token.getClaimAsStringList(ASSIGNED_TENANTS_CLAIM).orEmpty()
    val parsed = raw.mapNotNull(::parseTenant)
    if (parsed.size < raw.size) {
        log.warn(
            "Ignored {} malformed entries in the '{}' claim; check the Keycloak mapper",
            raw.size - parsed.size, ASSIGNED_TENANTS_CLAIM,
        )
    }
    return parsed
}

private fun clientTenant(token: Jwt, selected: TenantId?): TenantId {
    val own = token.getClaimAsString(TENANT_CLAIM)?.let(::parseTenant)
        ?: throw TenantForbiddenException("Token has no $TENANT_CLAIM")
    if (selected != null && selected != own) throw TenantForbiddenException("Cannot act on another organization")
    return own
}

/** The nil UUID is rejected: it is Hibernate's [NO_TENANT] sentinel, so it would run as "no tenant". */
private fun parseTenant(raw: String): TenantId? =
    runCatching { UUID.fromString(raw.trim()) }.getOrNull()
        ?.takeIf { it != NO_TENANT }
        ?.let(::TenantId)