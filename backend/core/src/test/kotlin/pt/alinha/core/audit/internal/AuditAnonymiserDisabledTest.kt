package pt.alinha.core.audit.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration

/** alinha#74: without a pepper nothing is anonymised, and a retention shorter than a year is refused. */
class AuditAnonymiserDisabledTest {
    @Test
    fun `without a pepper the job does nothing`() {
        val anonymiser = AuditAnonymiser(org.springframework.jdbc.core.simple.JdbcClient.create(org.mockito.Mockito.mock(javax.sql.DataSource::class.java)), AuditAnonymisationProperties())

        assertThat(anonymiser.anonymiseOnce()).isZero()
    }

    @Test
    fun `an age under one year is refused`() {
        assertThrows<IllegalArgumentException> { AuditAnonymisationProperties(after = Duration.ofDays(364)) }
    }
}
