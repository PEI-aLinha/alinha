package pt.alinha.core.aigateway.internal

import org.slf4j.LoggerFactory
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.AiServiceUnavailableException.Companion.INVALID_BODY
import pt.alinha.core.aigateway.AiServiceUnavailableException.Companion.NOT_CONFIGURED

/**
 * When an endpoint lets an AI Gateway exception escape, the page gets a Problem Details body with a stable `code`
 * (ADR 0003) and a plain Portuguese `detail`, and shows its deterministic result with the "AI unavailable" notice
 * (#35). The AI Service's own status and code stay in the logs: they are not sent to the browser. A controller's own
 * `@ExceptionHandler` still wins (lowest precedence).
 *
 * - The service is down or busy (no answer, a 5xx, a 429, an open circuit): 503 `AI_UNAVAILABLE` with `Retry-After`.
 * - No AI Service in this deployment (`not_configured`): 503 `AI_UNAVAILABLE` without `Retry-After`: retrying will
 *   not help, but the page still carries on without AI.
 * - The service refused our request (another 4xx) or answered with something that is not a draft: a bug on one
 *   side, which a retry would repeat: 502 `AI_SERVICE_ERROR`, logged as an error.
 * - A draft that failed the checks: 502 `AI_DRAFT_REJECTED`.
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
class AiProblems(private val properties: AiServiceProperties) {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(AiServiceUnavailableException::class)
    fun unavailable(e: AiServiceUnavailableException): ResponseEntity<ProblemDetail> = when {
        e.code == NOT_CONFIGURED ->
            ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(problem(HttpStatus.SERVICE_UNAVAILABLE, AI_UNAVAILABLE, NOT_CONFIGURED_DETAIL))
        isOurFault(e) -> {
            log.error("AI Service refused the request or sent no draft (status={}, code={})", e.status, e.code)
            ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(problem(HttpStatus.BAD_GATEWAY, AI_SERVICE_ERROR, REJECTED_DETAIL))
        }
        else ->
            ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, properties.openFor.toSeconds().coerceAtLeast(1).toString())
                .body(problem(HttpStatus.SERVICE_UNAVAILABLE, AI_UNAVAILABLE, UNAVAILABLE_DETAIL))
    }

    @ExceptionHandler(AiDraftRejectedException::class)
    fun rejected(e: AiDraftRejectedException): ResponseEntity<ProblemDetail> =
        ResponseEntity.status(HttpStatus.BAD_GATEWAY)
            .body(problem(HttpStatus.BAD_GATEWAY, AI_DRAFT_REJECTED, REJECTED_DETAIL))

    /** A 4xx other than 429, or an answer that is not a draft: retrying sends the same request and gets the same. */
    private fun isOurFault(e: AiServiceUnavailableException): Boolean {
        val status = e.status ?: return false
        return e.code == INVALID_BODY || (status in CLIENT_ERRORS && status != TOO_MANY_REQUESTS)
    }

    private fun problem(status: HttpStatus, code: String, detail: String) =
        ProblemDetail.forStatusAndDetail(status, detail).apply { setProperty("code", code) }

    companion object {
        const val AI_UNAVAILABLE = "AI_UNAVAILABLE"
        const val AI_DRAFT_REJECTED = "AI_DRAFT_REJECTED"
        const val AI_SERVICE_ERROR = "AI_SERVICE_ERROR"
        const val UNAVAILABLE_DETAIL =
            "As sugestões de IA não estão disponíveis de momento. Pode continuar: o resto da página não depende delas."
        const val NOT_CONFIGURED_DETAIL =
            "As sugestões de IA não estão ativas neste serviço. Pode continuar: o resto da página não depende delas."
        const val REJECTED_DETAIL =
            "Não foi possível obter uma sugestão de IA fiável desta vez. Pode continuar sem ela ou tentar mais tarde."
        private const val TOO_MANY_REQUESTS = 429
        private val CLIENT_ERRORS = 400..499
    }
}
