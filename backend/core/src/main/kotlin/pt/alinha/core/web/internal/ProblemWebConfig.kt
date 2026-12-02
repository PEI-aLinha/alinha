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
import org.springframework.web.servlet.HandlerExceptionResolver
import org.springframework.web.servlet.ModelAndView
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver

/**
 * Answers Problem Details for the errors no `@ExceptionHandler` took: a `ResponseStatusException` or any other
 * Spring [ErrorResponse] (unknown path, wrong method, ...) and an unreadable body. Without it Spring sends them to
 * `/error`, which answers Boot's own JSON and drops the `code` and `Retry-After` of the core's problems.
 *
 * A resolver rather than a global `@RestControllerAdvice`: it runs only after the `@ExceptionHandler`s, so a
 * plugin's own advice always wins. Errors it does not know (500s) still go to `/error`.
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
        log.debug("Answering {} for {}", problem.status, ex.javaClass.simpleName)
        // Without a code it is Spring's own error, whose detail is English and technical: say it plainly instead.
        if (!problem.hasCode()) problem.detail = genericDetail(HttpStatusCode.valueOf(problem.status))
        response.writeProblem(problem.withContractDefaults(), headers)
        return ModelAndView()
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
