package pt.alinha.bff.auth

import org.slf4j.LoggerFactory
import org.springframework.core.annotation.Order
import org.springframework.http.HttpMethod
import org.springframework.security.authentication.AuthenticationServiceException
import org.springframework.security.oauth2.jwt.JwtException
import org.springframework.stereotype.Component
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.WebExceptionHandler
import pt.alinha.bff.problem.BffProblem
import pt.alinha.bff.problem.writeProblem
import reactor.core.publisher.Mono

private val log = LoggerFactory.getLogger(LogoutTokenErrorHandler::class.java)

/**
 * A logout token the framework cannot even decode (e.g. one without the `events` claim) is a bad request, not a server
 * error. Spring Security 7.1 lets such a token end as an [AuthenticationServiceException], which would otherwise be a 500
 * on the endpoint Keycloak calls.
 */
@Component
@Order(-2) // before Boot's error handler
class LogoutTokenErrorHandler : WebExceptionHandler {
    override fun handle(exchange: ServerWebExchange, ex: Throwable): Mono<Void> {
        val request = exchange.request
        if (request.method != HttpMethod.POST || !request.path.value().startsWith(BACK_CHANNEL_PATH) || !isTokenError(ex)) {
            return Mono.error(ex)
        }
        log.warn("Back-channel logout refused: the token could not be decoded ({})", ex.javaClass.simpleName)
        return exchange.writeProblem(BffProblem.LOGOUT_TOKEN_INVALID)
    }

    private fun isTokenError(ex: Throwable): Boolean =
        generateSequence(ex) { it.cause }.any { it is JwtException } && ex is AuthenticationServiceException

    private companion object {
        const val BACK_CHANNEL_PATH = "/logout/connect/back-channel/"
    }
}
