package pt.alinha

import java.nio.file.Files
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.BDDMockito.given
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import pt.alinha.core.compliance.ApplicabilityQuery
import pt.alinha.core.compliance.ApplicabilityResult
import pt.alinha.core.compliance.CompanySize
import pt.alinha.core.compliance.Nis2Classification

/**
 * The whole application, without the demo profile, over a frameworks folder where `soc-cmm/v1` is not released yet:
 * starting it is refused with its own answer (#233).
 */
@Testcontainers
@AutoConfigureMockMvc
@DirtiesContext
@SpringBootTest(classes = [AlinhaApplication::class])
@Import(UnreleasedFrameworkStartTest.AnsweredScope::class)
class UnreleasedFrameworkStartTest {
    /** The organization has answered the scope questions, so a start gets as far as the catalogue. */
    @TestConfiguration
    class AnsweredScope {
        @Bean
        @Primary
        fun answeredApplicability(): ApplicabilityQuery = object : ApplicabilityQuery {
            override fun current() =
                ApplicabilityResult("test", CompanySize.MEDIUM, Nis2Classification.IMPORTANT, false, emptyList())
        }
    }

    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:17")

        private val frameworksDir = Files.createTempDirectory("frameworks").also(::writeFrameworksWithADraft)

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
            registry.add("alinha.frameworks.dir") { frameworksDir.toString() }
            registry.add("alinha.frameworks.released-only") { "true" }
        }
    }

    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var jdbc: JdbcTemplate

    @MockitoBean private lateinit var jwtDecoder: JwtDecoder

    private val tenant = UUID.randomUUID()

    @Test
    fun `starting an unreleased framework is refused and nothing is created`() {
        start("soc-cmm").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("FRAMEWORK_NOT_RELEASED") }
            jsonPath("$.detail") { value("Este regulamento ainda não está disponível.") }
        }

        val created = jdbc.queryForObject(
            "select count(*) from assessment.assessment where tenant_id = ?", Long::class.java, tenant,
        )
        assertThat(created).isZero()
    }

    @Test
    fun `a framework with no catalogue keeps its own answer`() {
        start("iso-27001").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("CATALOGUE_NOT_FOUND") }
        }
    }

    @Test
    fun `the traceability of an unreleased framework gives the same answer`() {
        signIn("consultant", "tenants", listOf(tenant.toString()))

        mvc.get("/api/dashboard-reports/traceability/soc-cmm") {
            header("Authorization", "Bearer token")
            header("X-Alinha-Tenant", tenant.toString())
        }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("FRAMEWORK_NOT_RELEASED") }
        }
    }

    private fun signIn(role: String, tenantClaim: String, value: Any) {
        val jwt = Jwt.withTokenValue("token").header("alg", "none").subject(UUID.randomUUID().toString())
            .claim("email_verified", true)
            .claim("realm_access", mapOf("roles" to listOf(role)))
            .claim(tenantClaim, value)
            .build()
        given(jwtDecoder.decode(anyString())).willReturn(jwt)
    }

    private fun start(framework: String): ResultActionsDsl {
        signIn("responsible", "tenant_id", tenant.toString())
        return mvc.post("/api/assessment/assessments") {
            header("Authorization", "Bearer token")
            contentType = MediaType.APPLICATION_JSON
            content = """{"framework": "$framework"}"""
        }
    }
}
