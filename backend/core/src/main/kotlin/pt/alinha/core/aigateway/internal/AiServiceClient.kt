package pt.alinha.core.aigateway.internal

import io.micrometer.observation.ObservationRegistry
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import pt.alinha.core.aigateway.AiServiceUnavailableException
import tools.jackson.databind.json.JsonMapper

/** The AI Service's `POST /v1/drafts`, body in and body out. Checking both bodies is the gateway's job. */
interface AiServiceClient {
    /** @throws AiServiceUnavailableException when the service cannot be reached or answers with an error. */
    fun createDraft(body: Map<String, Any?>): Map<String, Any?>
}

/**
 * Over HTTP with the shared service token. The response body is never put in an exception or a log: it may echo the
 * context. From an error body only a short `code` is kept (contract `Error.code`), and only if it looks like one.
 */
@Component
class HttpAiServiceClient internal constructor(
    private val properties: AiServiceProperties,
    restClientBuilder: RestClient.Builder,
) : AiServiceClient {

    /** With the application's observation registry, so the calls get `http.client.requests` metrics and traces. */
    @Autowired
    constructor(properties: AiServiceProperties, observations: ObjectProvider<ObservationRegistry>) : this(
        properties,
        RestClient.builder()
            .requestFactory(
                SimpleClientHttpRequestFactory().apply {
                    setConnectTimeout(properties.connectTimeout)
                    setReadTimeout(properties.readTimeout)
                },
            )
            .observationRegistry(observations.getIfAvailable { ObservationRegistry.NOOP }),
    )

    private val http = restClientBuilder.baseUrl(properties.baseUrl.trimEnd('/')).build()
    private val json = JsonMapper.builder().build()

    private val breaker = CircuitBreaker(properties.circuitFailureThreshold, properties.circuitOpenFor)

    override fun createDraft(body: Map<String, Any?>): Map<String, Any?> {
        if (!properties.configured()) throw AiServiceUnavailableException(null, "not_configured")
        if (!breaker.allows()) throw AiServiceUnavailableException(null, "circuit_open")
        try {
            val answer = call(body)
            breaker.succeeded()
            return answer
        } catch (e: AiServiceUnavailableException) {
            // A 4xx is the request's fault, not the service's: it must not open the circuit for everyone.
            if (e.status == null || e.status >= 500) breaker.failed() else breaker.succeeded()
            throw e
        }
    }

    private fun call(body: Map<String, Any?>): Map<String, Any?> {
        try {
            return http.post()
                .uri(DRAFTS)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .headers { it.setBearerAuth(properties.token) }
                .body(body)
                .exchange { _, response ->
                    val status = response.statusCode.value()
                    if (!response.statusCode.is2xxSuccessful) {
                        throw AiServiceUnavailableException(status, errorCode(response.body.readNBytes(MAX_ERROR_BYTES)))
                    }
                    try {
                        response.bodyTo(BODY) ?: throw AiServiceUnavailableException(status, "invalid_body")
                    } catch (_: RestClientException) {
                        throw AiServiceUnavailableException(status, "invalid_body")
                    }
                }
        } catch (e: AiServiceUnavailableException) {
            throw e
        } catch (_: RestClientException) {
            // Connection refused, timeout, ...: the cause's message may hold the URL or body, so it is not kept.
            throw AiServiceUnavailableException(null, "unreachable")
        }
    }

    private fun errorCode(bytes: ByteArray): String? = try {
        json.readTree(bytes).get("code")?.takeIf { it.isString }?.asString()?.takeIf { SAFE_CODE.matches(it) }
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val DRAFTS = "/v1/drafts"
        const val MAX_ERROR_BYTES = 4096
        val SAFE_CODE = Regex("[a-z_]{1,40}")
        val BODY = object : ParameterizedTypeReference<Map<String, Any?>>() {}
    }
}
