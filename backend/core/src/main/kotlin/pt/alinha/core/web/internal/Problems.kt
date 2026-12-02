package pt.alinha.core.web.internal

import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.security.access.AccessDeniedException
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.nio.charset.StandardCharsets

/**
 * RFC 9457 Problem Details as the contract's `Problem` (contracts/openapi/alinha.yaml). Every problem is
 * `type: about:blank`: the meaning is in the stable `code` (ADR 0003), and `detail` is shown to the user, in Portuguese.
 */
internal val PROBLEM_TYPE: URI = URI.create("about:blank")

/** Codes the core answers for every endpoint, plugins included. Listed in the contract's `Problem` description. */
internal object CoreProblemCodes {
    const val UNAUTHENTICATED = "UNAUTHENTICATED"
    const val FORBIDDEN = "FORBIDDEN"
    const val TENANT_FORBIDDEN = "TENANT_FORBIDDEN"
    const val INVALID_TENANT_HEADER = "INVALID_TENANT_HEADER"
}

internal const val CODE_PROPERTY = "code"

/*
 * What the user reads for a problem that has no message of its own. The sentences are those of the status table in
 * docs/ui-text.md (§Errors), the same ones the frontend's `errorMessage()` falls back to; a test keeps them there.
 */
private const val INVALID_DATA = "Alguns dados não estão corretos. Reveja-os e tente de novo."
private const val NOT_FOUND = "Não encontrámos o que procura. Pode ter sido apagado."
private const val CHANGED_MEANWHILE = "Estes dados foram alterados entretanto. Atualize a página e tente de novo."
private const val UNAVAILABLE = "O serviço está com dificuldades. Tente de novo dentro de alguns minutos."
private const val UNEXPECTED = "Ocorreu um erro inesperado. Tente de novo."

private val GENERIC_DETAILS = mapOf(
    HttpStatus.BAD_REQUEST to INVALID_DATA,
    HttpStatus.UNAUTHORIZED to "A sua sessão terminou. Entre novamente para continuar.",
    HttpStatus.FORBIDDEN to "Não tem permissão para fazer isto.",
    HttpStatus.NOT_FOUND to NOT_FOUND,
    HttpStatus.GONE to NOT_FOUND,
    HttpStatus.CONFLICT to CHANGED_MEANWHILE,
    HttpStatus.PRECONDITION_FAILED to CHANGED_MEANWHILE,
    HttpStatus.CONTENT_TOO_LARGE to "O ficheiro é demasiado grande.",
    HttpStatus.UNPROCESSABLE_CONTENT to INVALID_DATA,
    HttpStatus.TOO_MANY_REQUESTS to "Fez muitos pedidos seguidos. Aguarde um pouco e tente de novo.",
)

internal fun genericDetail(status: HttpStatusCode): String =
    HttpStatus.resolve(status.value())?.let(GENERIC_DETAILS::get)
        ?: if (status.is5xxServerError) UNAVAILABLE else UNEXPECTED

/** A problem with the contract's `type`, a stable [code] and a Portuguese [detail]. */
internal fun problem(status: HttpStatusCode, code: String, detail: String): ProblemDetail =
    ProblemDetail.forStatusAndDetail(status, detail).apply {
        type = PROBLEM_TYPE
        setProperty(CODE_PROPERTY, code)
    }

/**
 * Fills what the contract requires and Spring leaves out: `type`, and a `code` from the status (`NOT_FOUND`) when the
 * problem has none. Status and detail are kept.
 */
internal fun ProblemDetail.withContractDefaults(): ProblemDetail = apply {
    if (type == null) type = PROBLEM_TYPE
    if (!hasCode()) setProperty(CODE_PROPERTY, HttpStatus.resolve(status)?.name ?: "HTTP_$status")
}

internal fun ProblemDetail.hasCode(): Boolean = properties?.get(CODE_PROPERTY) != null

/** A refusal with its own [code] and [detail], answered as 403 by the security handlers. */
internal open class CodedAccessDeniedException(
    message: String,
    val code: String,
    val detail: String,
) : AccessDeniedException(message)

private val json = JsonMapper.builder().build()

/**
 * Writes [problem] outside Spring MVC (security filters, exception resolvers). A plain map, so the `code` extension
 * is a top-level member as RFC 9457 requires, whatever mixins the application's JSON mapper has.
 */
internal fun HttpServletResponse.writeProblem(problem: ProblemDetail, headers: HttpHeaders = HttpHeaders.EMPTY) {
    val body = linkedMapOf<String, Any?>(
        "type" to (problem.type ?: PROBLEM_TYPE).toString(),
        "title" to problem.title,
        "status" to problem.status,
        "detail" to problem.detail,
        "instance" to problem.instance?.toString(),
    ).filterValues { it != null } + problem.properties.orEmpty()
    status = problem.status
    headers.forEach { name, values -> values.forEach { addHeader(name, it) } }
    contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
    characterEncoding = StandardCharsets.UTF_8.name()
    writer.write(json.writeValueAsString(body))
    flushBuffer()
}
