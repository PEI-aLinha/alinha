package pt.alinha

import com.jayway.jsonpath.JsonPath
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.BDDMockito.given
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import org.springframework.web.context.request.RequestContextHolder
import pt.alinha.core.compliance.RoadmapActions
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.TenantId

/**
 * Risk & Assets and Assessment with both real beans in the whole application: each plugin's own tests fake the other
 * side (`RoadmapActions`, `RiskAssetsApi`), so only this test notices a missing bean or a broken transaction.
 */
@Testcontainers
@AutoConfigureMockMvc
@DirtiesContext
@SpringBootTest(classes = [AlinhaApplication::class])
class RiskRoadmapWiringTest {
    companion object {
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
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var roadmapActions: RoadmapActions
    @Autowired private lateinit var tenants: TenantContext
    @Autowired private lateinit var transactions: PlatformTransactionManager

    @MockitoBean private lateinit var jwtDecoder: JwtDecoder

    private val tenant = UUID.randomUUID()

    @BeforeEach
    fun organizationWithAnEmptyRoadmap() {
        val assessment = UUID.randomUUID()
        jdbc.update(
            """insert into assessment.assessment (id, tenant_id, framework, catalogue_version, nis2_classification,
                   rules_version, scope_input, status, created_at, updated_at)
               values (?, ?, 'nis2-qnrcs', 1, 'IMPORTANT', 'test', '{}'::jsonb, 'VALIDATED', now(), now())""",
            assessment, tenant,
        )
        jdbc.update(
            "insert into assessment.roadmap (id, tenant_id, assessment_id, rules_version, generated_at) values (?, ?, ?, 'test', now())",
            UUID.randomUUID(), tenant, assessment,
        )
    }

    @AfterEach
    fun clearCaller() = SecurityContextHolder.clearContext()

    @Test
    fun `a risk saved with a proposed action links it, and the roadmap shows the risk`() {
        signInAsConsultant()

        val saved = mvc.post("/api/risk-assets/risks") {
            header("Authorization", "Bearer token")
            header("X-Alinha-Tenant", tenant.toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"threat": "Ransomware cifra o servidor", "likelihood": 3, "impact": 3,
                "treatment": "mitigate", "actionIds": [], "proposedActions": ["Isolar as cópias de segurança"]}"""
        }.andExpect { status { isCreated() } }.andReturn().response.contentAsString
        val riskId: String = JsonPath.read(saved, "$.id")
        val actionId: String = JsonPath.read(saved, "$.actionIds[0]")

        mvc.get("/api/assessment/roadmap") {
            header("Authorization", "Bearer token")
            header("X-Alinha-Tenant", tenant.toString())
        }.andExpect {
            status { isOk() }
            jsonPath("$.rankingVersion") { value("roadmap-ranking/1") }
            jsonPath("$.actions[0].id") { value(actionId) }
            jsonPath("$.actions[0].linkedRisks[0].riskId") { value(riskId) }
        }
    }

    @Test
    fun `a proposed action is rolled back with the caller's transaction`() {
        // Outside a request, so the tenant comes from runAs.
        RequestContextHolder.resetRequestAttributes()
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken("user", "", "ROLE_consultant")

        tenants.runAs(TenantId(tenant)) {
            TransactionTemplate(transactions).executeWithoutResult { transaction ->
                assertThat(roadmapActions.addProposed("Isolar as cópias de segurança")).isNotNull
                transaction.setRollbackOnly()
            }
        }

        val stored = jdbc.queryForObject(
            "select count(*) from assessment.roadmap_action where tenant_id = ?", Long::class.java, tenant,
        )
        assertThat(stored).isZero()
    }

    private fun signInAsConsultant() {
        val jwt = Jwt.withTokenValue("token").header("alg", "none").subject(UUID.randomUUID().toString())
            .claim("email_verified", true)
            .claim("realm_access", mapOf("roles" to listOf("consultant")))
            .claim("tenants", listOf(tenant.toString()))
            .build()
        given(jwtDecoder.decode(anyString())).willReturn(jwt)
    }
}
