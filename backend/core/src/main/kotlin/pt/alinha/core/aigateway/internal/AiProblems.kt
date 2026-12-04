package pt.alinha.core.aigateway.internal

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

/**
 * When an endpoint lets an AI Gateway exception escape, the page gets a Problem Details body with a stable `code`
 * (ADR 0003) and a plain Portuguese `detail`, and shows its deterministic result with the "AI unavailable" notice
 * (#35). The AI Service's own status and code stay in the logs' world: they are not sent to the browser. A
 * controller's own `@ExceptionHandler` still wins (lowest precedence).
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
class AiProblems(private val properties: AiServiceProperties) {

    @ExceptionHandler(AiServiceUnavailableException::class)
    fun unavailable(e: AiServiceUnavailableException): ResponseEntity<ProblemDetail> =
        ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
            .header(HttpHeaders.RETRY_AFTER, properties.openFor.toSeconds().coerceAtLeast(1).toString())
            .body(problem(HttpStatus.SERVICE_UNAVAILABLE, AI_UNAVAILABLE, UNAVAILABLE_DETAIL))

    @ExceptionHandler(AiDraftRejectedException::class)
    fun rejected(e: AiDraftRejectedException): ResponseEntity<ProblemDetail> =
        ResponseEntity.status(HttpStatus.BAD_GATEWAY)
            .body(problem(HttpStatus.BAD_GATEWAY, AI_DRAFT_REJECTED, REJECTED_DETAIL))

    private fun problem(status: HttpStatus, code: String, detail: String) =
        ProblemDetail.forStatusAndDetail(status, detail).apply { setProperty("code", code) }

    companion object {
        const val AI_UNAVAILABLE = "AI_UNAVAILABLE"
        const val AI_DRAFT_REJECTED = "AI_DRAFT_REJECTED"
        const val UNAVAILABLE_DETAIL =
            "As sugestões de IA não estão disponíveis de momento. Pode continuar: o resto da página não depende delas."
        const val REJECTED_DETAIL =
            "Não foi possível obter uma sugestão de IA fiável desta vez. Pode continuar sem ela ou tentar mais tarde."
    }
}
