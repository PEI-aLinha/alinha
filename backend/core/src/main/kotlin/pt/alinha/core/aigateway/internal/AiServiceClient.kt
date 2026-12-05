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
import pt.alinha.core.aigateway.AiServiceUnavailableException.Companion.CIRCUIT_OPEN
import pt.alinha.core.aigateway.AiServiceUnavailableException.Companion.INVALID_BODY
import pt.alinha.core.aigateway.AiServiceUnavailableException.Companion.NOT_CONFIGURED
import pt.alinha.core.aigateway.AiServiceUnavailableException.Companion.UNREACHABLE
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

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
    private val clock: Clock = Clock.systemUTC(),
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
    private val circuit = CircuitBreaker(properties.failureThreshold, properties.openFor, clock)

    override fun createDraft(body: Map<String, Any?>): Map<String, Any?> {
        if (!properties.isConfigured) throw AiServiceUnavailableException(null, NOT_CONFIGURED)
        val permit = circuit.tryAcquire() ?: throw AiServiceUnavailableException(null, CIRCUIT_OPEN)
        return try {
            call(body).also { circuit.succeeded(permit) }
        } catch (e: AiServiceUnavailableException) {
            if (isOutage(e.status)) circuit.failed(permit) else circuit.succeeded(permit)
            throw e
        } catch (e: RuntimeException) {
            circuit.inconclusive(permit) // every allowed call reports, or a probe would keep the circuit open for good
            throw e
        }
    }

    /**
     * No answer (unreachable, timeout), or a 502, 503 or 504: the service, or what is in front of it, is down. Any
     * other answer, a 500 or a 429 included, is about this one request (a crafted input, one tenant's rate), and
     * counting it would let one tenant switch AI off for every tenant: the breaker is shared.
     */
    private fun isOutage(status: Int?) = status == null || status in OUTAGE_STATUSES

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
                        throw AiServiceUnavailableException(
                            status, errorCode(response.body.readNBytes(MAX_ERROR_BYTES)), retryAfter(response.headers.getFirst(RETRY_AFTER)),
                        )
                    }
                    try {
                        response.bodyTo(BODY) ?: throw AiServiceUnavailableException(status, INVALID_BODY)
                    } catch (_: RestClientException) {
                        throw AiServiceUnavailableException(status, INVALID_BODY)
                    }
                }
        } catch (e: AiServiceUnavailableException) {
            throw e
        } catch (_: RestClientException) {
            // Connection refused, timeout, ...: the cause's message may hold the URL or body, so it is not kept.
            throw AiServiceUnavailableException(null, UNREACHABLE)
        }
    }

    /** `Retry-After` in seconds (the AI Service's form) or as an HTTP date; null when absent or unreadable. */
    private fun retryAfter(value: String?): Duration? {
        val text = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        text.toLongOrNull()?.let { return if (it >= 0) Duration.ofSeconds(it) else null }
        return runCatching {
            Duration.between(clock.instant(), ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant())
        }.getOrNull()?.takeIf { !it.isNegative }
    }

    private fun errorCode(bytes: ByteArray): String? = try {
        json.readTree(bytes).get("code")?.takeIf { it.isString }?.asString()?.takeIf { SAFE_CODE.matches(it) }
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val DRAFTS = "/v1/drafts"
        const val MAX_ERROR_BYTES = 4096
        const val RETRY_AFTER = "Retry-After"
        val OUTAGE_STATUSES = setOf(502, 503, 504)
        val SAFE_CODE = Regex("[a-z_]{1,40}")
        val BODY = object : ParameterizedTypeReference<Map<String, Any?>>() {}
    }
}
