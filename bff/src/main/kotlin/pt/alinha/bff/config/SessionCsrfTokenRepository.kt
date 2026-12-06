package pt.alinha.bff.config

import org.springframework.security.web.server.csrf.CookieServerCsrfTokenRepository
import org.springframework.security.web.server.csrf.CsrfToken
import org.springframework.security.web.server.csrf.DefaultCsrfToken
import org.springframework.security.web.server.csrf.ServerCsrfTokenRepository
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import java.util.UUID

/** Header and cookie names the shell uses (`withCsrf` in `frontend/shell/src/http.ts`). */
const val CSRF_HEADER = "X-XSRF-TOKEN"
const val CSRF_COOKIE = "XSRF-TOKEN"
const val CSRF_PARAMETER = "_csrf"

private val SESSION_ATTRIBUTE = "${SessionCsrfTokenRepository::class.java.name}.TOKEN"

/**
 * CSRF token bound to the session (#222). The token lives in the WebSession (Redis) and is only ever loaded and
 * checked from there, so a cookie/header pair from another session, or one the BFF never issued, is refused.
 *
 * The shell cannot read the session, so every save also writes a readable copy in the `XSRF-TOKEN` cookie, which the
 * shell echoes in `X-XSRF-TOKEN` (or the `_csrf` form field on logout). The cookie is only a way to hand the token to
 * the page: it is never trusted. When the request's cookie does not hold the session's token (deleted, or left over
 * from an older session), loading writes it again, so a reload always recovers.
 *
 * Spring's `WebSessionServerCsrfTokenRepository` is not used because it renames the session on every save
 * (`changeSessionId`): a call the shell has in flight with the old id would then lose its session. Renaming is not needed here: the token is only
 * created for a signed-in session (see `csrfCookieWebFilter`), and the login already renames the session.
 */
class SessionCsrfTokenRepository(
    private val cookie: CookieServerCsrfTokenRepository =
        CookieServerCsrfTokenRepository.withHttpOnlyFalse().apply {
            setCookieName(CSRF_COOKIE)
            setHeaderName(CSRF_HEADER)
        },
) : ServerCsrfTokenRepository {

    override fun generateToken(exchange: ServerWebExchange): Mono<CsrfToken> =
        Mono.fromCallable { DefaultCsrfToken(CSRF_HEADER, CSRF_PARAMETER, UUID.randomUUID().toString()) }

    /** A null token (logout) removes it from the session and expires the cookie. */
    override fun saveToken(exchange: ServerWebExchange, token: CsrfToken?): Mono<Void> =
        exchange.session
            .doOnNext { session ->
                when (token) {
                    null -> session.attributes.remove(SESSION_ATTRIBUTE)
                    else -> session.attributes[SESSION_ATTRIBUTE] = token
                }
            }
            .then(cookie.saveToken(exchange, token))

    override fun loadToken(exchange: ServerWebExchange): Mono<CsrfToken> =
        exchange.session.mapNotNull { it.getAttribute<CsrfToken>(SESSION_ATTRIBUTE) }.flatMap { token ->
            val sent = exchange.request.cookies.getFirst(CSRF_COOKIE)?.value
            if (sent == token.token) Mono.just(token) else cookie.saveToken(exchange, token).thenReturn(token)
        }
}
