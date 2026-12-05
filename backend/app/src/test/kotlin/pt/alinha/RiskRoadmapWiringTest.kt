package pt.alinha

import com.jayway.jsonpath.JsonPath
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.BDDMockito.given
import org.mockito.Mockito.doReturn
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import org.springframework.web.context.request.RequestContextHolder
import pt.alinha.core.access.Permissions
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

    /** The core's real permission registry, spied so one test can take `roadmap:edit` away from the consultant. */
    @MockitoSpyBean private lateinit var permissions: Permissions

    private val tenant = UUID.randomUUID()

    @BeforeEach
    fun organizationWithAnEmptyRoadmap() {
        roadmapOf(tenant, daysAgo = 0)
    }

    /** A roadmap of [tenant] planned [daysAgo] days ago (its own assessment, as one roadmap per assessment). */
    private fun roadmapOf(tenant: UUID, daysAgo: Int): UUID {
        val assessment = UUID.randomUUID()
        val roadmap = UUID.randomUUID()
        jdbc.update(
            """insert into assessment.assessment (id, tenant_id, framework, catalogue_version, nis2_classification,
                   rules_version, scope_input, status, created_at, updated_at)
               values (?, ?, 'nis2-qnrcs', 1, 'IMPORTANT', 'test', '{}'::jsonb, 'VALIDATED', now(), now())""",
            assessment, tenant,
        )
        jdbc.update(
            """insert into assessment.roadmap (id, tenant_id, assessment_id, rules_version, generated_at)
               values (?, ?, ?, 'test', now() - make_interval(days => ?))""",
            roadmap, tenant, assessment, daysAgo,
        )
        return roadmap
    }

    /** A planned (control) action of [roadmap], owned by [tenant]. */
    private fun plannedAction(tenant: UUID, roadmap: UUID): UUID {
        val action = UUID.randomUUID()
        jdbc.update(
            """insert into assessment.roadmap_action (id, tenant_id, roadmap_id, position, control_id, title, priority,
                   owner, due_on, legal_references, evidence, proposed)
               values (?, ?, ?, 0, 'GV.OC-01', 'Definir a política de segurança', 'HIGH', 'RESPONSIBLE',
                   current_date + 30, '[]'::jsonb, '[]'::jsonb, false)""",
            action, tenant, roadmap,
        )
        return action
    }

    private fun saveRisk(actionIds: List<UUID> = emptyList(), proposedActions: List<String> = emptyList()): ResultActionsDsl =
        mvc.post("/api/risk-assets/risks") {
            header("Authorization", "Bearer token")
            header("X-Alinha-Tenant", tenant.toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"threat": "Ransomware cifra o servidor", "likelihood": 3, "impact": 3, "treatment": "mitigate",
                "actionIds": [${actionIds.joinToString { "\"$it\"" }}],
                "proposedActions": [${proposedActions.joinToString { "\"$it\"" }}]}"""
        }

    /** A risk of [tenant] saved through the API and linked to a planned action of its current roadmap. */
    private fun savedRisk(): String {
        val current = jdbc.queryForObject(
            "select id from assessment.roadmap where tenant_id = ?", UUID::class.java, tenant,
        )!!
        val saved = saveRisk(actionIds = listOf(plannedAction(tenant, current)))
            .andExpect { status { isCreated() } }.andReturn().response.contentAsString
        return JsonPath.read(saved, "$.id")
    }

    private fun updateRisk(
        id: String,
        actionIds: List<UUID> = emptyList(),
        proposedActions: List<String> = emptyList(),
    ): ResultActionsDsl =
        mvc.put("/api/risk-assets/risks/$id") {
            header("Authorization", "Bearer token")
            header("X-Alinha-Tenant", tenant.toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"version": 0, "threat": "Ransomware cifra o servidor", "likelihood": 3, "impact": 3,
                "treatment": "mitigate", "actionIds": [${actionIds.joinToString { "\"$it\"" }}],
                "proposedActions": [${proposedActions.joinToString { "\"$it\"" }}]}"""
        }

    /** Everything a refused update must leave as it was. */
    private fun stored(): List<Any> = listOf(
        jdbc.queryForList("select * from riskassets.risk where tenant_id = ?", tenant),
        count("assessment.roadmap_action"),
        count("audit.audit_event"),
    )

    private fun linkedActions(id: String): List<String> {
        val body = mvc.get("/api/risk-assets/risks/$id") {
            header("Authorization", "Bearer token")
            header("X-Alinha-Tenant", tenant.toString())
        }.andExpect { status { isOk() } }.andReturn().response.contentAsString
        return JsonPath.read(body, "$.actionIds")
    }

    private fun count(table: String, tenant: UUID = this.tenant): Long =
        jdbc.queryForObject("select count(*) from $table where tenant_id = ?", Long::class.java, tenant)!!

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

    @Test
    fun `a risk editor without roadmap edit cannot propose actions, and nothing is written`() {
        signInAsConsultant()
        doReturn(false).`when`(permissions).has("roadmap", "edit")

        saveRisk(proposedActions = listOf("Isolar as cópias de segurança")).andExpect { status { isForbidden() } }

        assertThat(count("riskassets.risk")).isZero()
        assertThat(count("assessment.roadmap_action")).isZero()
        assertThat(count("audit.audit_event")).isZero()
    }

    @Test
    fun `the roadmap writer itself refuses a caller without roadmap edit, whoever calls it`() {
        RequestContextHolder.resetRequestAttributes()
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken("user", "", "ROLE_responsible")

        assertThatThrownBy { tenants.runAs(TenantId(tenant)) { roadmapActions.addProposed("Isolar as cópias de segurança") } }
            .isInstanceOf(AccessDeniedException::class.java)

        assertThat(count("assessment.roadmap_action")).isZero()
        assertThat(count("audit.audit_event")).isZero()
    }

    @Test
    fun `an action of another organization is refused as a field error, and nothing is written`() {
        signInAsConsultant()
        val other = UUID.randomUUID()
        val theirs = plannedAction(other, roadmapOf(other, daysAgo = 0))

        saveRisk(actionIds = listOf(theirs)).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.errors[0].field") { value("actionIds") }
        }

        assertThat(count("riskassets.risk")).isZero()
        assertThat(count("audit.audit_event")).isZero()
    }

    @Test
    fun `a planned action of an older roadmap cannot be newly linked`() {
        signInAsConsultant()
        val older = plannedAction(tenant, roadmapOf(tenant, daysAgo = 30))

        saveRisk(actionIds = listOf(older)).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.errors[0].field") { value("actionIds") }
        }

        assertThat(count("riskassets.risk")).isZero()
    }

    @Test
    fun `an update cannot propose actions without roadmap edit, and the stored risk stays as it was`() {
        signInAsConsultant()
        val risk = savedRisk()
        val linked = linkedActions(risk)
        val before = stored()
        doReturn(false).`when`(permissions).has("roadmap", "edit")

        updateRisk(risk, proposedActions = listOf("Isolar as cópias de segurança"))
            .andExpect { status { isForbidden() } }

        assertThat(stored()).isEqualTo(before)
        assertThat(linkedActions(risk)).isEqualTo(linked)
    }

    @Test
    fun `an update cannot link another organization's action, and the stored risk stays as it was`() {
        signInAsConsultant()
        val risk = savedRisk()
        val linked = linkedActions(risk)
        val before = stored()
        val other = UUID.randomUUID()
        val theirs = plannedAction(other, roadmapOf(other, daysAgo = 0))

        updateRisk(risk, actionIds = listOf(theirs)).andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.errors[0].field") { value("actionIds") }
        }

        assertThat(stored()).isEqualTo(before)
        assertThat(linkedActions(risk)).isEqualTo(linked)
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
