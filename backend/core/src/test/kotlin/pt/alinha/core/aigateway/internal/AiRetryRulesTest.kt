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
    fun `a rejected draft is a 502 with a stable code`() {
        val response = problems.rejected(AiDraftRejectedException(AiDraftRejection.NO_SOURCES))

        assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_GATEWAY)
        assertThat(response.body!!.properties).containsEntry("code", AiProblems.AI_DRAFT_REJECTED)
        assertThat(response.body!!.detail).doesNotContain("NO_SOURCES")
    }
}
