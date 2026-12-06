package pt.alinha.bff.problem

import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import tools.jackson.databind.json.JsonMapper

/**
 * The BFF's own error answers, as the contract's `Problem` (RFC 9457, contracts/openapi/alinha.yaml): always
 * `type: about:blank`, a stable `code` and a `detail` the shell can show, in Portuguese. Errors from the application
 * pass through unchanged.
 * A detail that stands for a plain status uses the sentence of docs/ui-text.md (§Errors).
 */
enum class BffProblem(val status: HttpStatus, val detail: String) {
    UNAUTHENTICATED(HttpStatus.UNAUTHORIZED, "A sua sessão terminou. Entre novamente para continuar."),
    CSRF_INVALID(HttpStatus.FORBIDDEN, "A página está desatualizada. Recarregue a página e tente de novo."),
    FORBIDDEN(HttpStatus.FORBIDDEN, "Não tem permissão para fazer isto."),
    LOGOUT_TOKEN_INVALID(HttpStatus.BAD_REQUEST, "O pedido de fim de sessão não é válido."),
    TOO_MANY_REQUESTS(
        HttpStatus.TOO_MANY_REQUESTS,
        "Fez muitos pedidos seguidos. Aguarde um pouco e tente de novo.",
    ),
}

private const val PROBLEM_TYPE = "about:blank"

private val json = JsonMapper.builder().build()

/** Answers [problem] with the extra [headers] (`Retry-After`, say). */
fun ServerWebExchange.writeProblem(problem: BffProblem, headers: HttpHeaders = HttpHeaders.EMPTY): Mono<Void> {
    val body = linkedMapOf(
        "type" to PROBLEM_TYPE,
        "title" to problem.status.reasonPhrase,
        "status" to problem.status.value(),
        "detail" to problem.detail,
        "code" to problem.name,
    )
    response.statusCode = problem.status
    response.headers.addAll(headers)
    response.headers.contentType = MediaType.APPLICATION_PROBLEM_JSON
    return response.writeWith(Mono.fromSupplier { response.bufferFactory().wrap(json.writeValueAsBytes(body)) })
}
