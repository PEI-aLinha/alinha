package pt.alinha.core.tenant.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.server.ResponseStatusException
import pt.alinha.core.tenant.RejectedInput
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class RegistrationRateLimiterTest {
    private val clock = object : Clock() {
        var now: Instant = Instant.parse("2026-11-16T10:00:00Z")
        override fun instant() = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?) = this
    }
    private val limiter = RegistrationRateLimiter(ProvisioningProperties(maxPerClientPerHour = 2), clock)

    private fun from(ip: String) {
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(MockHttpServletRequest().apply { remoteAddr = ip }))
    }

    @AfterEach
    fun clear() = RequestContextHolder.resetRequestAttributes()

    @Test
    fun `a client over its hourly attempts gets 429 until the window passes`() {
        from("10.0.0.1")
        repeat(2) { limiter.limit(LimitedAction.REGISTRATION, "u1") { } }
        clock.now = clock.now.plusSeconds(600)

        val error = assertThrows<ResponseStatusException> { limiter.limit(LimitedAction.REGISTRATION, "u1") { } }

        assertThat(error.statusCode).isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
        assertThat(error.body.properties?.get("code")).isEqualTo(TOO_MANY_REGISTRATIONS)
        // The oldest attempt leaves the hour 3000 s from now.
        assertThat(error.headers.getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("3000")
        clock.now = clock.now.plusSeconds(3001)
        assertThat(limiter.limit(LimitedAction.REGISTRATION, "u1") { "ok" }).isEqualTo("ok")
    }

    @Test
    fun `failed attempts count too`() {
        from("10.0.0.1")
        repeat(2) { runCatching { limiter.limit(LimitedAction.REGISTRATION, "u1") { error("boom") } } }

        assertThrows<ResponseStatusException> { limiter.limit(LimitedAction.REGISTRATION, "u1") { } }
    }

    @Test
    fun `an attempt the platform could not serve (503) costs the client nothing`() {
        from("10.0.0.1")
        val outage = RegistrationProblem(
            HttpStatus.SERVICE_UNAVAILABLE, "Identity provider unavailable", IDENTITY_UNAVAILABLE, IDENTITY_RETRY_AFTER,
        )
        // A user following Retry-After through a Keycloak outage must not end up with an hour-long 429.
        repeat(5) { assertThrows<ResponseStatusException> { limiter.limit(LimitedAction.REGISTRATION, "u1") { throw outage } } }

        assertThat(limiter.limit(LimitedAction.REGISTRATION, "u1") { "ok" }).isEqualTo("ok")
        assertThat(limiter.limit(LimitedAction.REGISTRATION, "u1") { "ok" }).isEqualTo("ok")
        assertThrows<ResponseStatusException> { limiter.limit(LimitedAction.REGISTRATION, "u1") { } }
    }

    @Test
    fun `other clients keep their own allowance`() {
        from("10.0.0.1")
        repeat(2) { limiter.limit(LimitedAction.REGISTRATION, "u1") { } }

        from("10.0.0.2")
        assertThat(limiter.limit(LimitedAction.REGISTRATION, "u1") { "ok" }).isEqualTo("ok")
    }

    @Test
    fun `overlapping attempts from one client are only counted, not refused`() {
        // A double submit is the provisioner's 503 REGISTRATION_BUSY (one per account), not a 429 from here.
        from("10.0.0.1")

        assertThat(limiter.limit(LimitedAction.REGISTRATION, "u1") { limiter.limit(LimitedAction.REGISTRATION, "u1") { "ok" } }).isEqualTo("ok")
        assertThrows<ResponseStatusException> { limiter.limit(LimitedAction.REGISTRATION, "u1") { } }
    }

    @Test
    fun `calls outside an HTTP request are not limited`() {
        repeat(5) { limiter.limit(LimitedAction.REGISTRATION, "u1") { } }
    }

    @Test
    fun `Retry-After is whole seconds, rounded up and never 0`() {
        assertThat(retryAfterSeconds(java.time.Duration.ofMillis(1))).isEqualTo(1)
        assertThat(retryAfterSeconds(java.time.Duration.ofMillis(1500))).isEqualTo(2)
        assertThat(retryAfterSeconds(java.time.Duration.ZERO)).isEqualTo(1)
    }

    @Test
    fun `IPv6 clients are limited by their 64-bit prefix`() {
        assertThat(clientKey("2001:db8:1:2:aaaa::1")).isEqualTo(clientKey("2001:db8:1:2:bbbb::9"))
        assertThat(clientKey("2001:db8:1:2::1")).isNotEqualTo(clientKey("2001:db8:1:3::1"))
        assertThat(clientKey("::ffff:10.0.0.1")).isEqualTo("10.0.0.1")
        assertThat(clientKey("10.0.0.1")).isEqualTo("10.0.0.1")
        assertThat(clientKey("not-an-ip.example")).isEqualTo("not-an-ip.example")
    }

    @Test
    fun `hex-only names are not IP literals and are kept as they are`() {
        // These would otherwise reach InetAddress.getByName and be looked up in DNS.
        assertThat(clientKey("cafe")).isEqualTo("cafe")
        assertThat(clientKey("dead.beef")).isEqualTo("dead.beef")
        assertThat(clientKey("cafe1")).isEqualTo("cafe1")
        assertThat(clientKey("1.2.3")).isEqualTo("1.2.3")
        assertThat(clientKey("256.0.0.1")).isEqualTo("256.0.0.1")
    }

    private class NifTaken : RuntimeException("NIF already registered"), RejectedInput

    private val ceilinged = RegistrationRateLimiter(ProvisioningProperties(maxPerClientPerHour = 2, ceilingPerHour = 4, accountCeilingPerHour = 4), clock)

    private fun refusal(status: HttpStatus) = RegistrationProblem(status, "refused", "REFUSED")

    private fun assertTooMany(block: () -> Unit) {
        val error = assertThrows<ResponseStatusException> { block() }
        assertThat(error.statusCode).isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
    }

    @Test
    fun `refusals of the data (a RejectedInput, the core's 409 and 422) leave the allowance (alinha#220)`() {
        from("10.0.0.1")
        val refusals = listOf(NifTaken(), refusal(HttpStatus.CONFLICT), refusal(HttpStatus.UNPROCESSABLE_CONTENT))
        refusals.forEach { thrown -> runCatching { limiter.limit(LimitedAction.REGISTRATION, "u1") { throw thrown } } }

        repeat(2) { assertThat(limiter.limit(LimitedAction.REGISTRATION, "u1") { "ok" }).isEqualTo("ok") }
    }

    @Test
    fun `refusals count toward the ceiling, so they are not unlimited`() {
        from("10.0.0.1")
        repeat(4) { assertThrows<NifTaken> { ceilinged.limit(LimitedAction.REGISTRATION, "u1") { throw NifTaken() } } }

        assertTooMany { ceilinged.limit(LimitedAction.REGISTRATION, "u1") { } }
    }

    @Test
    fun `a status thrown by caller code without the marker counts, whatever it is`() {
        listOf(HttpStatus.CONFLICT, HttpStatus.UNPROCESSABLE_CONTENT, HttpStatus.SERVICE_UNAVAILABLE).forEach { status ->
            from("10.0.1.${status.value() % 200}")
            repeat(2) {
                runCatching { limiter.limit(LimitedAction.REGISTRATION, "u-$status") { throw ResponseStatusException(status) } }
            }

            assertTooMany { limiter.limit(LimitedAction.REGISTRATION, "u-$status") { } }
        }
    }

    @Test
    fun `many accounts behind one IP share the registration ceiling (ADR 0004)`() {
        from("10.0.0.1")
        (1..4).forEach { ceilinged.limit(LimitedAction.REGISTRATION, "account-$it") { } }

        assertTooMany { ceilinged.limit(LimitedAction.REGISTRATION, "account-5") { } }
        from("10.0.0.2")
        assertThat(ceilinged.limit(LimitedAction.REGISTRATION, "account-5") { "ok" }).isEqualTo("ok")
    }

    @Test
    fun `an attempt refused by the ceiling takes nothing from the account's allowance`() {
        from("10.0.0.1")
        (1..4).forEach { ceilinged.limit(LimitedAction.REGISTRATION, "account-$it") { } }
        repeat(3) { assertTooMany { ceilinged.limit(LimitedAction.REGISTRATION, "u1") { } } }

        from("10.0.0.2")
        assertThat(ceilinged.limit(LimitedAction.REGISTRATION, "u1") { "ok" }).isEqualTo("ok")
    }

    @Test
    fun `the ceiling's Retry-After is the time until its oldest attempt leaves the hour`() {
        from("10.0.0.1")
        (1..4).forEach { ceilinged.limit(LimitedAction.REGISTRATION, "account-$it") { } }
        clock.now = clock.now.plusSeconds(600)

        val error = assertThrows<ResponseStatusException> { ceilinged.limit(LimitedAction.REGISTRATION, "u1") { } }

        assertThat(error.headers.getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("3000")
    }

    @Test
    fun `an outage counts toward neither the allowance nor the ceiling`() {
        from("10.0.0.1")
        repeat(10) {
            runCatching { ceilinged.limit(LimitedAction.REGISTRATION, "u1") { throw refusal(HttpStatus.SERVICE_UNAVAILABLE) } }
        }

        assertThat(ceilinged.limit(LimitedAction.REGISTRATION, "u1") { "ok" }).isEqualTo("ok")
    }

    @Test
    fun `accepting invitations has its own ceiling per account`() {
        from("10.0.0.1")
        repeat(4) { runCatching { ceilinged.limit(LimitedAction.INVITATION, "u1") { throw refusal(HttpStatus.CONFLICT) } } }

        assertTooMany { ceilinged.limit(LimitedAction.INVITATION, "u1") { } }
        (1..10).forEach { ceilinged.limit(LimitedAction.INVITATION, "analyst-$it") { } }
    }

    @Test
    fun `a RejectedInput on an invitation leaves the allowance and counts toward the ceiling`() {
        from("10.0.0.1")
        repeat(4) { assertThrows<NifTaken> { ceilinged.limit(LimitedAction.INVITATION, "u1") { throw NifTaken() } } }

        assertTooMany { ceilinged.limit(LimitedAction.INVITATION, "u1") { } }
    }

    @Test
    fun `one account keeps one invitation allowance across IPs`() {
        from("10.0.0.1")
        limiter.limit(LimitedAction.INVITATION, "u1") { }
        from("10.0.0.2")
        limiter.limit(LimitedAction.INVITATION, "u1") { }

        from("10.0.0.3")
        assertTooMany { limiter.limit(LimitedAction.INVITATION, "u1") { } }
    }

    @Test
    fun `one account has a registration allowance on each IP (ADR 0004)`() {
        from("10.0.0.1")
        repeat(2) { limiter.limit(LimitedAction.REGISTRATION, "u1") { } }
        assertTooMany { limiter.limit(LimitedAction.REGISTRATION, "u1") { } }

        from("10.0.0.2")
        repeat(2) { assertThat(limiter.limit(LimitedAction.REGISTRATION, "u1") { "ok" }).isEqualTo("ok") }
    }

    private val officeLimited = RegistrationRateLimiter(
        ProvisioningProperties(
            maxPerClientPerHour = 2, ceilingPerHour = 4, accountCeilingPerHour = 4, invitationIpCeilingPerHour = 6,
        ),
        clock,
    )

    @Test
    fun `many accounts behind one IP share the invitation IP ceiling`() {
        from("10.0.0.1")
        val unknown = RegistrationProblem(HttpStatus.NOT_FOUND, "no invitation", "INVITATION_NOT_FOUND")
        (1..6).forEach { n -> runCatching { officeLimited.limit(LimitedAction.INVITATION, "account-$n") { throw unknown } } }

        assertTooMany { officeLimited.limit(LimitedAction.INVITATION, "account-7") { } }
        from("10.0.0.2")
        assertThat(officeLimited.limit(LimitedAction.INVITATION, "account-7") { "ok" }).isEqualTo("ok")
    }

    @Test
    fun `refused data counts toward the invitation IP ceiling and an outage does not`() {
        from("10.0.0.1")
        repeat(10) { n ->
            runCatching { officeLimited.limit(LimitedAction.INVITATION, "out-$n") { throw refusal(HttpStatus.SERVICE_UNAVAILABLE) } }
        }
        (1..6).forEach { n ->
            runCatching { officeLimited.limit(LimitedAction.INVITATION, "account-$n") { throw refusal(HttpStatus.CONFLICT) } }
        }

        assertTooMany { officeLimited.limit(LimitedAction.INVITATION, "account-7") { } }
    }

    @Test
    fun `one account's refused registrations do not use up the ceiling of its IP`() {
        val defaults = RegistrationRateLimiter(ProvisioningProperties(), clock)
        from("10.0.0.1")
        repeat(10) { assertThrows<NifTaken> { defaults.limit(LimitedAction.REGISTRATION, "u1") { throw NifTaken() } } }
        repeat(20) { assertTooMany { defaults.limit(LimitedAction.REGISTRATION, "u1") { } } }

        assertThat(defaults.limit(LimitedAction.REGISTRATION, "neighbour") { "ok" }).isEqualTo("ok")
    }

    @Test
    fun `one account's registration refusals are capped across IPs`() {
        val defaults = RegistrationRateLimiter(ProvisioningProperties(), clock)
        repeat(10) { n ->
            from("10.0.2.$n")
            assertThrows<NifTaken> { defaults.limit(LimitedAction.REGISTRATION, "u1") { throw NifTaken() } }
        }

        from("10.0.3.1")
        assertTooMany { defaults.limit(LimitedAction.REGISTRATION, "u1") { } }
    }

    @Test
    fun `one account takes at most a tenth of the invitation IP ceiling`() {
        val defaults = RegistrationRateLimiter(ProvisioningProperties(), clock)
        from("10.0.0.1")
        repeat(10) { assertThrows<NifTaken> { defaults.limit(LimitedAction.INVITATION, "u1") { throw NifTaken() } } }

        assertTooMany { defaults.limit(LimitedAction.INVITATION, "u1") { } }
    }

    @Test
    fun `an unset account ceiling is half a ceiling`() {
        assertThat(ProvisioningProperties().accountCeiling).isEqualTo(10)
        assertThat(ProvisioningProperties(ceilingPerHour = 30).accountCeiling).isEqualTo(15)
        assertThat(ProvisioningProperties(ceilingPerHour = 1).accountCeiling).isEqualTo(1)
        assertThat(ProvisioningProperties(accountCeilingPerHour = 7).accountCeiling).isEqualTo(7)
    }

    @Test
    fun `an unset invitation IP ceiling is five ceilings`() {
        assertThat(ProvisioningProperties().invitationIpCeiling).isEqualTo(100)
        assertThat(ProvisioningProperties(ceilingPerHour = 30).invitationIpCeiling).isEqualTo(150)
        assertThat(ProvisioningProperties(invitationIpCeilingPerHour = 7).invitationIpCeiling).isEqualTo(7)
    }

    @Test
    fun `an unset ceiling is 20, or four times a raised allowance`() {
        assertThat(ProvisioningProperties().ceiling).isEqualTo(20)
        assertThat(ProvisioningProperties(maxPerClientPerHour = 1).ceiling).isEqualTo(20)
        assertThat(ProvisioningProperties(maxPerClientPerHour = 1_000).ceiling).isEqualTo(4_000)
        assertThat(ProvisioningProperties(maxPerClientPerHour = 1_000, ceilingPerHour = 30).ceiling).isEqualTo(30)
    }

    @Test
    fun `an unknown invitation token (404) still counts`() {
        from("10.0.0.1")
        val unknown = RegistrationProblem(HttpStatus.NOT_FOUND, "no invitation", "INVITATION_NOT_FOUND")
        repeat(2) { runCatching { limiter.limit(LimitedAction.INVITATION, "u1") { throw unknown } } }

        assertThrows<ResponseStatusException> { limiter.limit(LimitedAction.INVITATION, "u1") { } }
    }

    @Test
    fun `five colleagues behind one office IP accept their invitations in a row (alinha#220)`() {
        from("10.0.0.1")
        val accepted = (1..5).map { n -> limiter.limit(LimitedAction.INVITATION, "analyst-$n") { "ok" } }

        assertThat(accepted).containsOnly("ok")
    }

    @Test
    fun `registering is per account and IP, apart from accepting invitations`() {
        from("10.0.0.1")
        repeat(2) { limiter.limit(LimitedAction.REGISTRATION, "u1") { } }

        assertThat(limiter.limit(LimitedAction.REGISTRATION, "u2") { "ok" }).isEqualTo("ok")
        assertThat(limiter.limit(LimitedAction.INVITATION, "u1") { "ok" }).isEqualTo("ok")
        assertThrows<ResponseStatusException> { limiter.limit(LimitedAction.REGISTRATION, "u1") { } }
    }
}
