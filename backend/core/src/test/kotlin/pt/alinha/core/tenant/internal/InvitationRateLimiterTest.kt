package pt.alinha.core.tenant.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

class InvitationRateLimiterTest {
    private var now = Instant.parse("2026-12-02T10:00:00Z")
    private val clock = object : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
    }
    private val limiter = InvitationRateLimiter(maxPerHour = 2, clock = clock)
    private val tenant = TenantId(UUID.randomUUID())

    @Test
    fun `over the limit it is a 429 that says when the oldest attempt leaves the hour`() {
        limiter.take(tenant)
        now = now.plus(Duration.ofMinutes(20))
        limiter.take(tenant)

        val error = assertThrows<RegistrationProblem> { limiter.take(tenant) }

        assertThat(error.statusCode).isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
        assertThat(error.body.properties?.get("code")).isEqualTo(TOO_MANY_INVITATIONS)
        assertThat(error.headers.getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("2400")
    }

    @Test
    fun `there is room again once an attempt is an hour old, and refused attempts took none`() {
        repeat(2) { limiter.take(tenant) }
        assertThrows<RegistrationProblem> { limiter.take(tenant) }

        now = now.plus(Duration.ofHours(1))

        repeat(2) { limiter.take(tenant) }
    }

    @Test
    fun `each organization has its own allowance`() {
        repeat(2) { limiter.take(tenant) }

        limiter.take(TenantId(UUID.randomUUID()))
    }
}
