package pt.alinha.bff.auth

import org.springframework.core.serializer.support.DeserializingConverter
import org.springframework.core.serializer.support.SerializingConverter
import org.springframework.data.redis.core.ReactiveStringRedisTemplate
import org.springframework.security.oauth2.client.oidc.authentication.logout.OidcLogoutToken
import org.springframework.security.oauth2.client.oidc.server.session.ReactiveOidcSessionRegistry
import org.springframework.security.oauth2.client.oidc.session.OidcSessionInformation
import org.springframework.stereotype.Component
import pt.alinha.bff.config.SESSION_MAX_AGE
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.util.Base64

private const val PREFIX = "alinha:bff:oidc:"
private const val SID_CLAIM = "sid"

/**
 * Which BFF session belongs to which Keycloak session, for OIDC back-channel logout (#218). Kept in Redis, next to the
 * sessions themselves: Keycloak's logout call may reach any BFF instance, not the one the person logged in through.
 *
 * - `alinha:bff:oidc:session:<BFF session id>` → the [OidcSessionInformation] (JDK-serialized, as Spring Session
 *   stores the session itself)
 * - `alinha:bff:oidc:sid:<Keycloak sid>` and `alinha:bff:oidc:sub:<subject>` → the BFF session ids, so a logout
 *   token finds them by `sid`, or by `sub` when it names no session.
 *
 * Every key expires with the session cookie ([SESSION_MAX_AGE]), so an abandoned session leaves nothing behind.
 */
@Component
class RedisOidcSessionRegistry(private val redis: ReactiveStringRedisTemplate) : ReactiveOidcSessionRegistry {

    private val serializer = SerializingConverter()
    private val deserializer = DeserializingConverter()

    override fun saveSessionInformation(info: OidcSessionInformation): Mono<Void> {
        val writes = listOfNotNull(
            redis.opsForValue().set(sessionKey(info.sessionId), encode(info), SESSION_MAX_AGE).then(),
            info.principal.getClaimAsString(SID_CLAIM)?.let { index(sidKey(it), info.sessionId) },
            index(subKey(subjectOf(info)), info.sessionId),
        )
        return Flux.concat(writes).then()
    }

    override fun removeSessionInformation(clientSessionId: String): Mono<OidcSessionInformation> =
        redis.opsForValue().getAndDelete(sessionKey(clientSessionId))
            .map(::decode)
            .flatMap { info -> unindex(info).thenReturn(info) }

    override fun removeSessionInformation(logoutToken: OidcLogoutToken): Flux<OidcSessionInformation> {
        // A logout token carries a `sid`, a `sub`, or both. With neither there is nothing to look up.
        val index = logoutToken.sessionId?.let(::sidKey) ?: logoutToken.subject?.let(::subKey) ?: return Flux.empty()
        return redis.opsForSet().members(index).concatMap { clientSessionId ->
            redis.opsForValue().get(sessionKey(clientSessionId))
                .map(::decode)
                .filter { matches(it, logoutToken) }
                .flatMap { removeSessionInformation(clientSessionId) }
        }
    }

    /** An ID token always has a `sub`; the types only say it may be null. */
    private fun subjectOf(info: OidcSessionInformation): String =
        checkNotNull(info.principal.subject) { "The OIDC session's ID token has no subject" }

    private fun index(key: String, clientSessionId: String): Mono<Void> =
        redis.opsForSet().add(key, clientSessionId).then(redis.expire(key, SESSION_MAX_AGE)).then()

    private fun unindex(info: OidcSessionInformation): Mono<Void> {
        val sid = info.principal.getClaimAsString(SID_CLAIM)
        val keys = listOfNotNull(sid?.let(::sidKey), subKey(subjectOf(info)))
        return Flux.fromIterable(keys).concatMap { redis.opsForSet().remove(it, info.sessionId) }.then()
    }

    /** Same rule as Spring's in-memory registry: same issuer, a shared audience, and the same `sid` (or `sub`). */
    private fun matches(info: OidcSessionInformation, token: OidcLogoutToken): Boolean {
        val user = info.principal
        val sameSession = token.sessionId
            ?.let { it == user.getClaimAsString(SID_CLAIM) }
            ?: (token.subject == user.subject)
        return sameSession &&
            user.issuer?.toString() == token.issuer?.toString() &&
            user.audience.orEmpty().any { it in token.audience.orEmpty() }
    }

    private fun encode(info: OidcSessionInformation): String =
        Base64.getEncoder().encodeToString(serializer.convert(info))

    private fun decode(value: String): OidcSessionInformation =
        deserializer.convert(Base64.getDecoder().decode(value)) as OidcSessionInformation

    private fun sessionKey(clientSessionId: String) = "${PREFIX}session:$clientSessionId"

    private fun sidKey(sid: String) = "${PREFIX}sid:$sid"

    private fun subKey(subject: String) = "${PREFIX}sub:$subject"
}
