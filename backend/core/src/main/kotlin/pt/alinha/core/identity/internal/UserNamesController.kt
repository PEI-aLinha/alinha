package pt.alinha.core.identity.internal

import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.ErrorResponseException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import pt.alinha.core.access.RequiresPermission
import pt.alinha.core.identity.DisplayName
import pt.alinha.core.identity.UserDirectory
import pt.alinha.core.identity.UserDirectory.Companion.MAX_SUBJECTS

/** Longest `sub` accepted; the platform's own columns allow 255 (e.g. `core.consultant_assignment`). */
private const val SUBJECT_MAX = 255
private const val VALIDATION_FAILED = "VALIDATION_FAILED"

/** `subjects` may hold nulls in the JSON: Kotlin's types are not checked inside a list, so they are checked here. */
data class UserNamesRequest(val subjects: List<String?>? = null)

/** [kind] is `person`, `system` or `removed`. */
data class UserName(val name: String, val kind: String)

data class UserNames(val names: Map<String, UserName>)

/**
 * `POST /api/users/names`: people's names for the subjects a screen shows (#204). A POST so a page of subjects fits
 * in the body; it reads only. Open to every role of an organization (`user:read`); the tenant is the request's, and
 * [UserDirectory] names nobody outside it.
 */
@RestController
class UserNamesController(private val directory: UserDirectory) {

    @RequiresPermission("user", "read")
    @PostMapping("/api/users/names")
    fun names(@RequestBody request: UserNamesRequest): UserNames {
        val subjects = validated(request.subjects)
        return UserNames(directory.names(subjects).mapValues { (_, name) -> name.toDto() })
    }

    private fun validated(subjects: List<String?>?): List<String> {
        if (subjects == null) throw invalid("Indique as pessoas a mostrar.")
        if (subjects.size > MAX_SUBJECTS) throw invalid("Peça no máximo $MAX_SUBJECTS pessoas de cada vez.")
        return subjects.map { subject ->
            if (subject.isNullOrBlank() || subject.length > SUBJECT_MAX) throw invalid("Uma das pessoas pedidas não é válida.")
            subject
        }
    }

    /** Problem Details, with the core's `Retry-After` when the identity provider is down. */
    @ExceptionHandler(ErrorResponseException::class)
    fun problem(e: ErrorResponseException): ResponseEntity<ProblemDetail> =
        ResponseEntity.status(e.statusCode).headers(e.headers).body(e.body)

    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun unreadable(): ResponseEntity<ProblemDetail> = problem(invalid("O pedido não é válido."))

    private fun invalid(detail: String) = ErrorResponseException(
        HttpStatus.BAD_REQUEST,
        ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, detail).apply { setProperty("code", VALIDATION_FAILED) },
        null,
    )

    private fun DisplayName.toDto() = UserName(name, kind.name.lowercase())
}
