package pt.alinha.bff.auth

import org.slf4j.LoggerFactory
import org.springframework.http.CacheControl
import org.springframework.security.core.Authentication
import org.springframework.security.oauth2.client.oidc.authentication.logout.OidcLogoutToken
import org.springframework.security.oauth2.client.oidc.server.session.ReactiveOidcSessionRegistry
import org.springframework.security.web.server.WebFilterExchange
import org.springframework.security.web.server.authentication.logout.ServerLogoutHandler
import org.springframework.session.ReactiveSessionRepository
import org.springframework.session.Session
import reactor.core.publisher.Mono

/**
 * Back-channel logout, once Spring has checked the logout token (signature, issuer, audience, event): deletes every
 * BFF session of that Keycloak session straight from the session store. Spring's default handler instead calls the
 * BFF's own logout endpoint over HTTP with each session's cookie, which needs the instance's own address and CSRF.
 */
class SessionRevokingLogoutHandler(
    private val registry: ReactiveOidcSessionRegistry,
    private val sessions: ReactiveSessionRepository<out Session>,
) : ServerLogoutHandler {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun logout(exchange: WebFilterExchange, authentication: Authentication): Mono<Void> {
        val token = authentication.principal as? OidcLogoutToken ?: return Mono.empty()
        // The logout token answer must not be cached (OIDC Back-Channel Logout 1.0, section 2.8).
        exchange.exchange.response.headers.cacheControl = CacheControl.noStore().headerValue
        return registry.removeSessionInformation(token)
            .concatMap { sessions.deleteById(it.sessionId).thenReturn(it.sessionId) }
            .count()
            .doOnNext { log.info("Back-channel logout ended {} BFF session(s)", it) }
            .then()
    }
}
