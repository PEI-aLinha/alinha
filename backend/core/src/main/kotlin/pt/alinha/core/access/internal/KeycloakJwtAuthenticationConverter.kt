package pt.alinha.core.access.internal

import org.springframework.core.convert.converter.Converter
import org.springframework.security.authentication.AbstractAuthenticationToken
import org.springframework.security.core.Authentication
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken

internal const val ROLE_PREFIX = "ROLE_"

/** Audit pseudonyms start with this (RNF15). A real `sub` never may, or it could pose as an anonymised actor. */
private const val PSEUDONYM_PREFIX = "anon-"

/** Realm roles of [authentication], without the prefix. Shared by the permission check and `/internal/me`. */
internal fun rolesOf(authentication: Authentication?): Set<String> =
    authentication?.authorities.orEmpty()
        .mapNotNull { it.authority }
        .filter { it.startsWith(ROLE_PREFIX) }
        .map { it.removePrefix(ROLE_PREFIX) }
        .toSet()

/**
 * Reads Keycloak's `realm_access.roles`. A missing or malformed claim means no roles, so access is denied.
 * A token whose `sub` looks like an audit pseudonym (`anon-...`) is refused (401).
 */
class KeycloakJwtAuthenticationConverter : Converter<Jwt, AbstractAuthenticationToken> {
    override fun convert(source: Jwt): AbstractAuthenticationToken {
        if (source.subject?.startsWith(PSEUDONYM_PREFIX) == true) {
            throw InvalidBearerTokenException("The token's subject is reserved for audit pseudonyms")
        }
        val realmAccess = source.claims["realm_access"] as? Map<*, *>
        val roles = (realmAccess?.get("roles") as? Collection<*>).orEmpty().filterIsInstance<String>()
        return JwtAuthenticationToken(source, roles.map { SimpleGrantedAuthority(ROLE_PREFIX + it) })
    }
}
