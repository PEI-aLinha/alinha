package pt.alinha.core.audit.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** alinha#74: what the job asks the database for must pass the database's own `now() - interval '1 year'`. */
class AuditAnonymisationCutoffTest {
    private fun databaseLimit(now: Instant) = now.atOffset(ZoneOffset.UTC).minusYears(1).toInstant()

    @Test
    fun `the default cutoff stays older than a calendar year that contains 29 February`() {
        val now = Instant.parse("2028-03-15T12:00:00Z")

        val cutoff = anonymisationCutoff(now, AuditAnonymisationProperties().after)

        assertThat(cutoff).isEqualTo(Instant.parse("2027-03-14T12:00:00Z"))
        assertThat(cutoff).isBefore(databaseLimit(now))
    }

    @Test
    fun `outside a leap year the cutoff still leaves room for clock differences`() {
        val now = Instant.parse("2026-12-05T12:00:00Z")

        assertThat(anonymisationCutoff(now, Duration.ofDays(365))).isBefore(databaseLimit(now))
    }

    @Test
    fun `a longer age is used as it is`() {
        val now = Instant.parse("2028-03-15T12:00:00Z")
        val after = Duration.ofDays(730)

        assertThat(anonymisationCutoff(now, after)).isEqualTo(now.minus(after))
    }

    @Test
    fun `a short pepper is refused at startup, a blank one means off`() {
        assertThrows<IllegalArgumentException> { AuditAnonymisationProperties(pepper = "fifteen-chars-x") }
        AuditAnonymisationProperties(pepper = "sixteen-chars-xx")
        AuditAnonymisationProperties(pepper = "")
    }
}
