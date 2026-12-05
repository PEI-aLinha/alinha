package pt.alinha

import java.util.UUID
import org.junit.jupiter.api.Test
import org.mockito.BDDMockito.given
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * The invitation allowance through a real request (ADR 0004): it belongs to the token's subject, not to its email, and
 * colleagues behind one address keep their own.
 */
@Testcontainers
@AutoConfigureMockMvc
@DirtiesContext
@SpringBootTest(classes = [AlinhaApplication::class])
class InvitationRateLimitWebTest {
    companion object {
        private const val ALLOWANCE = 5

        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:17")

        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
            registry.add("spring.flyway.user", postgres::getUsername)
            registry.add("spring.flyway.password", postgres::getPassword)
            registry.add("alinha.jobs.relay.enabled") { "false" }
            registry.add("alinha.jobs.results.enabled") { "false" }
        }
    }

    @Autowired private lateinit var mvc: MockMvc

    @MockitoBean private lateinit var jwtDecoder: JwtDecoder

    @Test
    fun `invitation attempts are counted per account, whatever its email, and not per address`() {
        val subject = UUID.randomUUID().toString()
        repeat(ALLOWANCE) { n ->
            accept(signIn("first-$n", subject, "person$n@empresa.pt")).andExpect { status { isNotFound() } }
        }

        accept(signIn("same-account", subject, "other@empresa.pt")).andExpect {
            status { isTooManyRequests() }
            jsonPath("$.code") { value("TOO_MANY_REGISTRATIONS") }
            header { exists("Retry-After") }
        }
        accept(signIn("colleague", UUID.randomUUID().toString(), "other@empresa.pt"))
            .andExpect { status { isNotFound() } }
    }

    private fun signIn(token: String, subject: String, email: String): String {
        val jwt = Jwt.withTokenValue(token).header("alg", "none").subject(subject)
            .claim("email", email)
            .claim("email_verified", true)
            .claim("realm_access", mapOf("roles" to listOf("registrant")))
            .build()
        given(jwtDecoder.decode(token)).willReturn(jwt)
        return token
    }

    /** An invitation the platform never issued. */
    private fun accept(accessToken: String) = mvc.post("/api/organization/invitations/accept") {
        header("Authorization", "Bearer $accessToken")
        contentType = MediaType.APPLICATION_JSON
        content = """{"token": "unknown-invitation"}"""
    }
}
