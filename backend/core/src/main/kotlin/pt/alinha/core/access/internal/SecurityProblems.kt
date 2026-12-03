package pt.alinha.core.access.internal

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.AuthenticationException
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.access.AccessDeniedHandler
import pt.alinha.core.web.internal.CodedAccessDeniedException
import pt.alinha.core.web.internal.CoreProblemCodes
import pt.alinha.core.web.internal.genericDetail
import pt.alinha.core.web.internal.problem
import pt.alinha.core.web.internal.writeProblem

/** 401 for a missing or invalid token: the bearer `WWW-Authenticate` header plus a Problem Details body. */
class ProblemAuthenticationEntryPoint : AuthenticationEntryPoint {
    private val bearer = BearerTokenAuthenticationEntryPoint()

    override fun commence(
        request: HttpServletRequest,
        response: HttpServletResponse,
        authException: AuthenticationException,
    ) {
        bearer.commence(request, response, authException) // sets the status and WWW-Authenticate only
        response.writeProblem(
            problem(HttpStatus.UNAUTHORIZED, CoreProblemCodes.UNAUTHENTICATED, genericDetail(HttpStatus.UNAUTHORIZED)),
        )
    }
}

/**
 * 403 as Problem Details: `FORBIDDEN` for a missing permission (RNF08), or the refusal's own code, such as
 * `TENANT_FORBIDDEN` for an organization the token does not hold (RNF03).
 */
class ProblemAccessDeniedHandler : AccessDeniedHandler {
    override fun handle(
        request: HttpServletRequest,
        response: HttpServletResponse,
        accessDeniedException: AccessDeniedException,
    ) {
        val coded = accessDeniedException as? CodedAccessDeniedException
        response.writeProblem(
            problem(
                HttpStatus.FORBIDDEN,
                coded?.code ?: CoreProblemCodes.FORBIDDEN,
                coded?.detail ?: genericDetail(HttpStatus.FORBIDDEN),
            ),
        )
    }
}
