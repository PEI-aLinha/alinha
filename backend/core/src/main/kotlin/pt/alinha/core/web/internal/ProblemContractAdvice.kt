package pt.alinha.core.web.internal

import org.springframework.core.MethodParameter
import org.springframework.http.MediaType
import org.springframework.http.ProblemDetail
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.server.ServerHttpRequest
import org.springframework.http.server.ServerHttpResponse
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice

/**
 * Plugins build their problems with `ProblemDetail.forStatusAndDetail`, which leaves `type` out: Spring 7 no longer
 * defaults it. Fill it (and a `code` when one is missing) on every Problem Details body, whoever wrote it. It only
 * completes the body: the plugin's status, code and detail are kept.
 */
@ControllerAdvice
class ProblemContractAdvice : ResponseBodyAdvice<Any> {
    override fun supports(returnType: MethodParameter, converterType: Class<out HttpMessageConverter<*>>) = true

    override fun beforeBodyWrite(
        body: Any?,
        returnType: MethodParameter,
        selectedContentType: MediaType,
        selectedConverterType: Class<out HttpMessageConverter<*>>,
        request: ServerHttpRequest,
        response: ServerHttpResponse,
    ): Any? = if (body is ProblemDetail) body.withContractDefaults() else body
}
