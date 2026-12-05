package pt.alinha.core.access.internal

import org.springframework.core.convert.converter.Converter
import org.springframework.security.authentication.AbstractAuthenticationToken
import org.springframework.security.core.Authentication
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken

internal const val ROLE_PREFIX = "ROLE_"

/** Realm roles of [authentication], without the prefix. Shared by the permission check and `/internal/me`. */
internal fun rolesOf(authentication: Authentication?): Set<String> =
    authentication?.authorities.orEmpty()
        .mapNotNull { it.authority }
        .filter { it.startsWith(ROLE_PREFIX) }
        .map { it.removePrefix(ROLE_PREFIX) }
        .toSet()

/**
 * The audit trail records `system` for jobs and event listeners (`AuditActor.SYSTEM`). A token with that `sub` would be
 * indistinguishable from them there, so it is refused (alinha#79). Keycloak subs are UUIDs: this never matches a real
 * account.
 */
private const val RESERVED_SUBJECT = "system"

/**
 * Reads Keycloak's `realm_access.roles`. A missing or malformed claim means no roles, so access is denied. A token
 * whose subject is the one reserved for the system is refused (401).
 */
class KeycloakJwtAuthenticationConverter : Converter<Jwt, AbstractAuthenticationToken> {
    override fun convert(source: Jwt): AbstractAuthenticationToken {
        if (source.subject?.trim().equals(RESERVED_SUBJECT, ignoreCase = true)) {
            throw InvalidBearerTokenException("The token's subject is reserved")
        }
        val realmAccess = source.claims["realm_access"] as? Map<*, *>
        val roles = (realmAccess?.get("roles") as? Collection<*>).orEmpty().filterIsInstance<String>()
        return JwtAuthenticationToken(source, roles.map { SimpleGrantedAuthority(ROLE_PREFIX + it) })
    }
}
