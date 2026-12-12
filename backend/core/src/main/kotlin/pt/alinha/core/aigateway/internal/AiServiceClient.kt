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

/** The contract's longest `timeoutSeconds` of a turn, and the AI Service's own LLM timeout. */
internal const val MAX_TURN_TIMEOUT_SECONDS = 120L

/** The AI Service's `POST /v1/drafts`, `POST /v1/agent/turns` and `GET /v1/excerpts`. Checking the bodies is the gateway's job. */
interface AiServiceClient {
    /** @throws AiServiceUnavailableException when the service cannot be reached or answers with an error. */
    fun createDraft(body: Map<String, Any?>): Map<String, Any?>

    /**
     * One step of a question that may call tools (`POST /v1/agent/turns`, ADR 0023).
     * @throws AiServiceUnavailableException as [createDraft]; a 404 means the service has no such path.
     */
    fun createAgentTurn(body: Map<String, Any?>): Map<String, Any?> =
        throw AiServiceUnavailableException(null, AiServiceUnavailableException.NOT_CONFIGURED)

    /**
     * The text of the knowledge-base excerpt [reference] (`GET /v1/excerpts`), or null when the service does not know it.
     * @throws AiServiceUnavailableException when the service cannot be reached or answers with another error.
     */
    fun getExcerpt(reference: String): String? =
        throw AiServiceUnavailableException(null, AiServiceUnavailableException.NOT_CONFIGURED)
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

    override fun createDraft(body: Map<String, Any?>): Map<String, Any?> = guarded { call(DRAFTS, body) }

    /**
     * A turn the tool loop gave less than the full time (ADR 0023) and that ran out of it says nothing about the
     * service: it does not count towards the circuit every organization shares, nor start the count over.
     */
    override fun createAgentTurn(body: Map<String, Any?>): Map<String, Any?> {
        val seconds = body[TIMEOUT_SECONDS] as? Number
        val shortened = seconds != null && seconds.toDouble() < MAX_TURN_TIMEOUT_SECONDS
        return guarded(says = { e -> !(shortened && e.status == GATEWAY_TIMEOUT && e.code == PROVIDER_TIMEOUT) }) {
            call(AGENT_TURNS, body)
        }
    }

    /** A 404 is an answer ("not in the knowledge base"), not an outage, and does not open the circuit. */
    override fun getExcerpt(reference: String): String? = guarded { excerpt(reference) }

    /** The circuit breaker around one call to the AI Service, whatever it is. */
    private fun <T> guarded(
        /** False for a failure that tells nothing about whether the service is up. */
        says: (AiServiceUnavailableException) -> Boolean = { true },
        block: () -> T,
    ): T {
        if (!properties.isConfigured) throw AiServiceUnavailableException(null, NOT_CONFIGURED)
        val permit = circuit.tryAcquire() ?: throw AiServiceUnavailableException(null, CIRCUIT_OPEN)
        // Every allowed call reports exactly once, whatever ends it (an Error included): a probe that never reported
        // would keep the circuit half open, and AI off for every tenant, until a restart.
        var report: (CircuitBreaker.Permit) -> Unit = circuit::inconclusive
        try {
            return block().also { report = circuit::succeeded }
        } catch (e: AiServiceUnavailableException) {
            if (says(e)) report = if (isOutage(e)) circuit::failed else circuit::succeeded
            throw e
        } finally {
            report(permit)
        }
    }

    /**
     * No answer (unreachable, timeout), or a 502, 503 or 504: the service, or what is in front of it, is down. Any
     * other answer, a 500 or a 429 included, is about this one request (a crafted input, one tenant's rate), and
     * counting it would let one tenant switch AI off for every tenant: the breaker is shared. For the same reason a
     * 502 `draft_truncated` (this one draft hit the output limit) does not count either.
     *
     * Timeouts (no answer within [AiServiceProperties.readTimeout], or the AI Service's own `504 provider_timeout`)
     * do count, on purpose: the read timeout sits above the LLM's own timeout, so reaching it means the LLM, or the
     * AI Service, is not answering in time for anyone, and every other tenant's call would wait just as long (a tool
     * loop's turn given less time is the exception, see [createAgentTurn]). A
     * single tenant whose context is too large is the cost of that: three such calls in a row close AI for 60 s, and
     * the page carries on without AI meanwhile, which is the documented fallback.
     *
     * One batched draft (more than 25 actions) makes up to 8 calls at once, so a single draft whose batches all time
     * out can open the shared breaker by itself. While it is half open only one batch gets the probe: the others fail
     * with `circuit_open`, and the queued path (`AiRequestRetrier`) tries the whole draft again later.
     */
    private fun isOutage(e: AiServiceUnavailableException) =
        e.status == null || (e.status in OUTAGE_STATUSES && e.code !in ONE_REQUEST_CODES)

    private fun excerpt(reference: String): String? {
        try {
            return http.get()
                .uri { it.path(EXCERPTS).queryParam("reference", "{reference}").build(reference) }
                .accept(MediaType.APPLICATION_JSON)
                .headers { it.setBearerAuth(properties.token) }
                .exchange { _, response ->
                    val status = response.statusCode.value()
                    if (status == NOT_FOUND) return@exchange null
                    if (!response.statusCode.is2xxSuccessful) {
                        throw AiServiceUnavailableException(
                            status, errorCode(response.body.readNBytes(MAX_ERROR_BYTES)), retryAfter(response.headers.getFirst(RETRY_AFTER)),
                        )
                    }
                    try {
                        (response.bodyTo(BODY)?.get("text") as? String)?.takeIf { it.isNotBlank() }
                            ?: throw AiServiceUnavailableException(status, INVALID_BODY)
                    } catch (_: RestClientException) {
                        throw AiServiceUnavailableException(status, INVALID_BODY)
                    }
                }
        } catch (e: AiServiceUnavailableException) {
            throw e
        } catch (_: RestClientException) {
            throw AiServiceUnavailableException(null, UNREACHABLE)
        }
    }

    private fun call(path: String, body: Map<String, Any?>): Map<String, Any?> {
        try {
            return http.post()
                .uri(path)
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
        const val AGENT_TURNS = "/v1/agent/turns"
        const val EXCERPTS = "/v1/excerpts"
        const val NOT_FOUND = 404
        const val GATEWAY_TIMEOUT = 504
        const val PROVIDER_TIMEOUT = "provider_timeout"
        const val TIMEOUT_SECONDS = "timeoutSeconds"
        const val MAX_ERROR_BYTES = 4096
        const val RETRY_AFTER = "Retry-After"
        val OUTAGE_STATUSES = setOf(502, 503, 504)

        /** Codes the AI Service sends with one of [OUTAGE_STATUSES] for a failure of this one request only. */
        val ONE_REQUEST_CODES = setOf("draft_truncated")

        /** The contract's Error.code: a short snake_case word, never free text. */
        val SAFE_CODE = Regex("[a-z][a-z0-9_]{0,63}")
        val BODY = object : ParameterizedTypeReference<Map<String, Any?>>() {}
    }
}
