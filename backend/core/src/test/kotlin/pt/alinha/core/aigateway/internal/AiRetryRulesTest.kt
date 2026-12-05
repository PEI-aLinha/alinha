package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiServiceUnavailableException
import java.time.Duration

class AiRetryRulesTest {
    private val base = Duration.ofSeconds(30)
    private val max = Duration.ofMinutes(15)

    @Test
    fun `backoff doubles per failure and stops at the maximum`() {
        assertThat(backoff(1, base, max)).isEqualTo(Duration.ofSeconds(30))
        assertThat(backoff(2, base, max)).isEqualTo(Duration.ofMinutes(1))
        assertThat(backoff(4, base, max)).isEqualTo(Duration.ofMinutes(4))
        assertThat(backoff(10, base, max)).isEqualTo(max)
        assertThat(backoff(1_000, base, max)).isEqualTo(max)
    }

    @Test
    fun `the retry settings are checked at start-up`() {
        assertThrows<IllegalArgumentException> { AiServiceProperties.Retry(maxAttempts = 0) }
        assertThrows<IllegalArgumentException> { AiServiceProperties.Retry(backoffBase = Duration.ZERO) }
        assertThrows<IllegalArgumentException> { AiServiceProperties.Retry(backoffMax = Duration.ofSeconds(1)) }
        assertThrows<IllegalArgumentException> { AiServiceProperties.Retry(circuitOpenDeadline = Duration.ZERO) }
    }

    @Test
    fun `a lease shorter than a call is refused, or a second instance would send the request again`() {
        assertThrows<IllegalArgumentException> {
            AiServiceProperties(readTimeout = Duration.ofMinutes(3), retry = AiServiceProperties.Retry(lease = Duration.ofMinutes(2)))
        }
    }

    private val problems = AiProblems(AiServiceProperties())

    @Test
    fun `an unavailable AI Service is a 503 with a stable code and no internal detail`() {
        val response = problems.unavailable(AiServiceUnavailableException(502, "upstream_secret_code"))

        assertThat(response.statusCode).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
        assertThat(response.headers.getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("60")
        val body = response.body!!
        assertThat(body.properties).containsEntry("code", AiProblems.AI_UNAVAILABLE)
        assertThat(body.detail).isEqualTo(AiProblems.UNAVAILABLE_DETAIL).doesNotContain("upstream_secret_code")
    }

    @Test
    fun `an open circuit, no answer, a 5xx or a 429 is a 503 to retry later`() {
        listOf(
            AiServiceUnavailableException(null, "circuit_open"),
            AiServiceUnavailableException(null, "unreachable"),
            AiServiceUnavailableException(500, null),
            AiServiceUnavailableException(429, "rate_limited"),
        ).forEach { e ->
            val response = problems.unavailable(e)

            assertThat(response.statusCode).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
            assertThat(response.headers.getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("60")
            assertThat(response.body!!.properties).containsEntry("code", AiProblems.AI_UNAVAILABLE)
        }
    }

    @Test
    fun `no AI Service in this deployment is a 503 that does not ask to retry`() {
        val response = problems.unavailable(AiServiceUnavailableException(null, "not_configured"))

        assertThat(response.statusCode).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE)
        assertThat(response.headers.containsHeader(HttpHeaders.RETRY_AFTER)).isFalse()
        assertThat(response.body!!.properties).containsEntry("code", AiProblems.AI_UNAVAILABLE)
        assertThat(response.body!!.detail).isEqualTo(AiProblems.NOT_CONFIGURED_DETAIL)
    }

    @Test
    fun `a 4xx refusal or an answer that is not a draft is a 502, never a 503 to retry`() {
        listOf(
            AiServiceUnavailableException(422, "invalid_request"),
            AiServiceUnavailableException(413, null),
            AiServiceUnavailableException(200, "invalid_body"),
        ).forEach { e ->
            val response = problems.unavailable(e)

            assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_GATEWAY)
            assertThat(response.headers.containsHeader(HttpHeaders.RETRY_AFTER)).isFalse()
            assertThat(response.body!!.properties).containsEntry("code", AiProblems.AI_SERVICE_ERROR)
            assertThat(response.body!!.detail).doesNotContain("invalid")
        }
    }

    @Test
    fun `a rejected draft is a 502 with a stable code`() {
        val response = problems.rejected(AiDraftRejectedException(AiDraftRejection.NO_SOURCES))

        assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_GATEWAY)
        assertThat(response.body!!.properties).containsEntry("code", AiProblems.AI_DRAFT_REJECTED)
        assertThat(response.body!!.detail).doesNotContain("NO_SOURCES")
    }
}
