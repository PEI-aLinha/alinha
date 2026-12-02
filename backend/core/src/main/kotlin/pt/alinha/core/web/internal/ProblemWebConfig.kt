package pt.alinha.core.web.internal

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.beans.TypeMismatchException
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.ProblemDetail
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.ErrorResponse
import org.springframework.web.ErrorResponseException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.HandlerExceptionResolver
import org.springframework.web.servlet.ModelAndView
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver

/**
 * Answers Problem Details for the errors no `@ExceptionHandler` took: a `ResponseStatusException` or any other
 * Spring [ErrorResponse] (unknown path, wrong method, ...) and an unreadable body. Without it Spring sends them to
 * `/error`, which answers Boot's own JSON and drops the `code` and `Retry-After` of the core's problems.
 *
 * The detail is kept when the problem has a `code`, or when the application raised a 4xx with its own message (a
 * plugin's `ResponseStatusException(NOT_FOUND, "Avaliação não encontrada")`). Anything else gets a generic sentence.
 *
 * A resolver rather than a global `@RestControllerAdvice`: it runs only after the `@ExceptionHandler`s, so a
 * plugin's own advice always wins. Exceptions that are not an [ErrorResponse] (a bug) still go to `/error`.
 */
class ProblemExceptionResolver : HandlerExceptionResolver {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun resolveException(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: Any?,
        ex: Exception,
    ): ModelAndView? {
        if (response.isCommitted) return null
        val (problem, headers) = when (ex) {
            is ErrorResponse -> ex.body to ex.headers
            is HttpMessageNotReadableException, is TypeMismatchException ->
                ProblemDetail.forStatus(HttpStatus.BAD_REQUEST) to HttpHeaders.EMPTY
            else -> return null
        }
        val status = HttpStatusCode.valueOf(problem.status)
        if (status.is5xxServerError) {
            log.warn("Answering {} for {}", problem.status, ex.javaClass.simpleName, ex)
        } else {
            log.debug("Answering {} for {}", problem.status, ex.javaClass.simpleName)
        }
        if (!problem.hasCode() && !hasOwnMessage(ex, problem)) problem.detail = genericDetail(status)
        response.writeProblem(problem.withContractDefaults(), headers)
        return ModelAndView()
    }

    /**
     * True for a 4xx the application raised with a message of its own, which ADR 0003 shows to the user. Spring's own
     * exceptions carry English, technical details, and a 5xx message may describe internals.
     */
    private fun hasOwnMessage(ex: Exception, problem: ProblemDetail): Boolean {
        if (ex !is ErrorResponseException || problem.detail.isNullOrBlank()) return false
        val type = ex.javaClass
        val raisedByApplication = type == ResponseStatusException::class.java ||
            type == ErrorResponseException::class.java ||
            !type.name.startsWith(SPRING_PACKAGE)
        return raisedByApplication && HttpStatusCode.valueOf(problem.status).is4xxClientError
    }

    private companion object {
        const val SPRING_PACKAGE = "org.springframework."
    }
}

@Configuration
class ProblemWebConfig : WebMvcConfigurer {
    /** Right after the `@ExceptionHandler` resolver, before Spring's resolvers that send the error to `/error`. */
    override fun extendHandlerExceptionResolvers(resolvers: MutableList<HandlerExceptionResolver>) {
        val afterHandlers = resolvers.indexOfFirst { it is ExceptionHandlerExceptionResolver } + 1
        resolvers.add(afterHandlers, ProblemExceptionResolver())
    }
}
