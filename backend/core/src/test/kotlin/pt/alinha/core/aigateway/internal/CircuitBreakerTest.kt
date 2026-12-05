package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

class CircuitBreakerTest {
    private var now = Instant.parse("2026-12-01T10:00:00Z")
    private val clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId) = this
        override fun instant() = now
    }
    private val breaker = CircuitBreaker(3, Duration.ofSeconds(30), clock)

    @Test
    fun `stays closed below the threshold and a success resets the count`() {
        repeat(2) { breaker.failed() }
        breaker.succeeded()
        repeat(2) { breaker.failed() }

        assertThat(breaker.allows()).isTrue()
    }

    @Test
    fun `opens at the threshold, then lets one probe through after the open period`() {
        repeat(3) { breaker.failed() }
        assertThat(breaker.allows()).isFalse()

        now = now.plusSeconds(29)
        assertThat(breaker.allows()).isFalse()

        now = now.plusSeconds(1)
        assertThat(breaker.allows()).isTrue() // the probe
        assertThat(breaker.allows()).isFalse() // others wait for its result
    }

    @Test
    fun `a failed probe opens it again and a successful one closes it`() {
        repeat(3) { breaker.failed() }
        now = now.plusSeconds(30)
        breaker.allows()
        breaker.failed()
        assertThat(breaker.allows()).isFalse()

        now = now.plusSeconds(30)
        breaker.allows()
        breaker.succeeded()
        assertThat(breaker.allows()).isTrue()
    }
}
