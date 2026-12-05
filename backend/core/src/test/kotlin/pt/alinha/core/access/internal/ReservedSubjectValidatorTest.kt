package pt.alinha.core.access.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.security.oauth2.jwt.Jwt
import pt.alinha.core.audit.internal.AuditActor
import pt.alinha.core.identity.UserDirectory
import java.time.Instant

class ReservedSubjectValidatorTest {
    private val validator = ReservedSubjectValidator()

    private fun jwt(subject: String): Jwt = Jwt.withTokenValue("t")
        .header("alg", "RS256")
        .subject(subject)
        .issuedAt(Instant.now())
        .expiresAt(Instant.now().plusSeconds(60))
        .build()

    @Test
    fun `rejects a token whose sub is the reserved system actor`() {
        val result = validator.validate(jwt(UserDirectory.SYSTEM_SUBJECT))

        assertThat(result.hasErrors()).isTrue()
        assertThat(result.errors.single().errorCode).isEqualTo("invalid_token")
    }

    @Test
    fun `accepts a token with any other sub`() {
        assertThat(validator.validate(jwt("4f1c6a9e-0b7d-4f0e-9a51-3c2f1d0e8b7a")).hasErrors()).isFalse()
    }

    @Test
    fun `the audit trail and the user directory share one reserved value`() {
        assertThat(AuditActor.SYSTEM).isEqualTo(UserDirectory.SYSTEM_SUBJECT)
    }
}
