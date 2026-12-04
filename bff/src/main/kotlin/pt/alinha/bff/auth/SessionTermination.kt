package pt.alinha.bff.auth

import org.springframework.security.oauth2.core.OAuth2AuthorizationException
import org.springframework.security.oauth2.core.OAuth2ErrorCodes
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

/**
 * True when Keycloak refused the refresh token itself (`invalid_grant`): it expired, its SSO session ended, or the
 * account was removed or disabled. Other token endpoint errors (Keycloak briefly unreachable) say nothing about the
 * account, so they never end a session.
 */
fun isRejectedRefreshToken(error: Throwable): Boolean =
    (error as? OAuth2AuthorizationException)?.error?.errorCode == OAuth2ErrorCodes.INVALID_GRANT

/**
 * Ends the BFF session: the Redis entry goes, tokens included, so the next call answers 401 and the shell sends the
 * person to the login. Without it a refused refresh token stays in the session and every later call tries it again.
 */
fun endSession(exchange: ServerWebExchange): Mono<Void> = exchange.session.flatMap { it.invalidate() }

/** Ends the session first when [error] is a refused refresh token, then fails with [error] unchanged. */
fun <T : Any> endSessionIfRejected(exchange: ServerWebExchange, error: Throwable): Mono<T> =
    if (isRejectedRefreshToken(error)) endSession(exchange).then(Mono.error(error)) else Mono.error(error)
