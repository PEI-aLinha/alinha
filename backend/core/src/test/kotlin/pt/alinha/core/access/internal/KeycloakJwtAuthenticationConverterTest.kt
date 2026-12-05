package pt.alinha.core.access.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException
import org.assertj.core.api.Assertions.assertThatThrownBy
import pt.alinha.core.audit.internal.AuditActor

class KeycloakJwtAuthenticationConverterTest {
    private val converter = KeycloakJwtAuthenticationConverter()

    private fun jwt(vararg claims: Pair<String, Any>): Jwt =
        Jwt.withTokenValue("token").header("alg", "none").subject("user-1").claims { it.putAll(claims) }.build()

    private fun authorities(jwt: Jwt) = converter.convert(jwt).authorities.map { it.authority }

    @Test
    fun `maps realm roles to role authorities`() {
        val token = jwt("realm_access" to mapOf("roles" to listOf("analyst", "consultant")))

        assertThat(authorities(token)).containsExactlyInAnyOrder("ROLE_analyst", "ROLE_consultant")
    }

    @Test
    fun `gives no authorities when realm_access is absent`() {
        assertThat(authorities(jwt("other" to "value"))).isEmpty()
    }

    @Test
    fun `gives no authorities when realm_access is malformed`() {
        assertThat(authorities(jwt("realm_access" to "analyst"))).isEmpty()
        assertThat(authorities(jwt("realm_access" to mapOf("roles" to "analyst")))).isEmpty()
        assertThat(authorities(jwt("realm_access" to mapOf("roles" to listOf(1, "analyst")))))
            .containsExactly("ROLE_analyst")
    }

    // alinha#79: the audit trail records `system` for jobs and listeners, so no person may act under that name.
    @Test
    fun `refuses a token whose subject is the audit actor reserved for the system`() {
        val token = Jwt.withTokenValue("token").header("alg", "none").subject(AuditActor.SYSTEM)
            .claim("realm_access", mapOf("roles" to listOf("consultant"))).build()

        assertThatThrownBy { converter.convert(token) }.isInstanceOf(InvalidBearerTokenException::class.java)
    }

    @Test
    fun `refuses the reserved subject whatever its case or surrounding spaces`() {
        listOf("SYSTEM", " system ", "System").forEach { subject ->
            val token = Jwt.withTokenValue("token").header("alg", "none").subject(subject).claim("scope", "x").build()
            assertThatThrownBy { converter.convert(token) }.describedAs(subject).isInstanceOf(InvalidBearerTokenException::class.java)
        }
    }

    @Test
    fun `accepts an ordinary subject`() {
        assertThat(authorities(jwt("realm_access" to mapOf("roles" to listOf("analyst"))))).containsExactly("ROLE_analyst")
    }
}
