package pt.alinha

import com.jayway.jsonpath.JsonPath
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import pt.alinha.core.compliance.Answer
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.core.compliance.ComplianceEngine
import pt.alinha.core.compliance.Evaluation
import pt.alinha.core.compliance.Evidence
import pt.alinha.core.compliance.EvidenceStrength
import pt.alinha.core.identity.UserDirectory
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.TenantMembership
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.exists

/**
 * Boots the real application with the `demo` profile, so db/demo runs against the schema the plugins' migrations
 * actually build. A plugin that renames or adds a NOT NULL column used by the seed fails here, not on the demo server.
 */
@Testcontainers
@ActiveProfiles("demo")
// Its own context (demo profile): close it while its container still runs, instead of at JVM shutdown.
@DirtiesContext
@AutoConfigureMockMvc
@SpringBootTest(classes = [AlinhaApplication::class])
class DemoSeedIntegrationTest {
    companion object {
        @Container
        @JvmStatic
        val postgres = PostgreSQLContainer("postgres:17")

        @DynamicPropertySource
        @JvmStatic
        fun datasource(registry: DynamicPropertyRegistry) {
            // Testcontainers maps the port on localhost, which DemoProfileGuard accepts as local development.
            registry.add("spring.datasource.url", postgres::getJdbcUrl)
            registry.add("spring.datasource.username", postgres::getUsername)
            registry.add("spring.datasource.password", postgres::getPassword)
            registry.add("spring.flyway.user", postgres::getUsername)
            registry.add("spring.flyway.password", postgres::getPassword)
            registry.add("alinha.jobs.relay.enabled") { "false" }
            registry.add("alinha.jobs.results.enabled") { "false" }
        }

        const val COMPONENTES_AGUEDA = "11111111-1111-4111-8111-111111111111"
        const val METALURGICA_AVEIRO = "22222222-2222-4222-8222-222222222222"
        const val DEMO_ASSESSMENT = "de330000-0000-4000-8000-000000000001"
        const val VALIDATED_ASSESSMENT = "de330000-0000-4000-8000-000000000002"
        const val AWAITING_ASSESSMENT = "de330000-0000-4000-8000-000000000003"
        const val LATICINIOS_ASSESSMENT = "de330000-0000-4000-8000-000000000004"
        const val ELETRO_ASSESSMENT = "de330000-0000-4000-8000-000000000005"
        const val ANALYST = "5eed0000-0000-4000-8000-000000000002"
        const val RESPONSIBLE = "5eed0000-0000-4000-8000-000000000001"
    }

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var catalogues: CatalogueRegistry

    @Autowired lateinit var engine: ComplianceEngine
    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var tenants: TenantContext

    @MockitoBean lateinit var jwtDecoder: JwtDecoder
    @MockitoSpyBean lateinit var membership: TenantMembership
    @MockitoSpyBean lateinit var contacts: ConsultantContacts
    @MockitoSpyBean lateinit var directory: UserDirectory

    private val personas = DemoPersonas.read(repoRoot())

    @Test
    fun `seeds both persona organizations into the migrated schema`() {
        val names = jdbc.queryForList(
            "select name from organization.organization_profile where tenant_id in (?::uuid, ?::uuid) order by name",
            String::class.java,
            COMPONENTES_AGUEDA,
            METALURGICA_AVEIRO,
        )
        assertThat(names).containsExactly("Componentes Águeda, Lda.", "Metalúrgica de Aveiro, S.A.")
    }

    @Test
    fun `every tenant in Marta's portfolio has a core tenant and an organization profile`() {
        val portfolio = realmUser("marta.ferreira@alinha.pt")["attributes"]["tenants"].strings()
        assertThat(portfolio).hasSize(12).doesNotHaveDuplicates()

        // Only the seed's tenants (owner `demo-seed:<id>`), so another tenant in the database does not matter.
        val seeded = jdbc.queryForList("select id::text from core.tenant where owner_subject like 'demo-seed:%'", String::class.java)
        val profiles = jdbc.queryForList("select tenant_id::text from organization.organization_profile", String::class.java)
        assertThat(seeded).containsExactlyInAnyOrderElementsOf(portfolio)
        assertThat(profiles).containsAll(portfolio)
    }

    @Test
    fun `the reset script deletes exactly the tenants in Marta's portfolio`() {
        val portfolio = realmUser("marta.ferreira@alinha.pt")["attributes"]["tenants"].strings()
        val script = Files.readString(repoRoot().resolve("scripts/reset-demo.sh"))
        val ids = Regex("'([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})'").findAll(script).map { it.groupValues[1] }
        assertThat(ids.toList()).containsExactlyInAnyOrderElementsOf(portfolio)
    }

    @Test
    fun `the persona users only see demo tenants`() {
        val demoTenants = jdbc.queryForList("select id::text from core.tenant where owner_subject like 'demo-seed:%'", String::class.java)
        assertThat(demoTenants).hasSize(12)

        // Every realm user with a tenant claim, so a persona added later is checked too.
        val claimsByUser =
            realm()["users"]
                .associate { it["username"].asString() to tenantClaims(it) }
                .filterValues { it.isNotEmpty() }

        claimsByUser.forEach { (user, claims) -> assertThat(demoTenants).describedAs(user).containsAll(claims) }
        assertThat(claimsByUser["rui.santos@compagueda.pt"]).containsExactly(COMPONENTES_AGUEDA)
        assertThat(claimsByUser["pedro.almeida@tiagueda.pt"]).containsExactly(COMPONENTES_AGUEDA)
        assertThat(claimsByUser["joao.pereira@alinha.pt"]).containsExactly(METALURGICA_AVEIRO)
    }

    private fun tenantClaims(user: JsonNode): List<String> =
        listOf("tenant_id", "tenants").flatMap { user["attributes"]?.get(it)?.strings().orEmpty() }

    @Test
    fun `the factory has a draft NIS2 assessment answering exactly its questionnaire, ready to submit`() {
        val assessment = jdbc.queryForMap(
            "select tenant_id::text as tenant, framework, catalogue_version, max_level, nis2_classification_official, " +
                "status " +
                "from assessment.assessment where id = ?::uuid",
            DEMO_ASSESSMENT,
        )
        assertThat(assessment["tenant"]).isEqualTo(COMPONENTES_AGUEDA)
        assertThat(assessment["status"]).isEqualTo("DRAFT")
        assertThat(assessment["nis2_classification_official"]).isEqualTo(true)

        val catalogue = catalogues.get(assessment["framework"] as String, assessment["catalogue_version"] as Int)!!
        // Levels are compared by position on the catalogue's own scale (ADR 0015).
        val maxLevel = catalogue.levelIndex(assessment["max_level"] as String)
        assertThat(maxLevel).describedAs("max_level").isNotNegative()
        val expected = catalogue.controls
            .filter { catalogue.levelIndex(it.level) <= maxLevel }
            .flatMap { c -> c.questions.map { it.id } }

        val answered = jdbc.queryForList(
            "select question_id from assessment.answer where assessment_id = ?::uuid and tenant_id = ?::uuid",
            String::class.java,
            DEMO_ASSESSMENT,
            COMPONENTES_AGUEDA,
        )
        assertThat(answered).containsExactlyInAnyOrderElementsOf(expected)
    }

    @Test
    fun `the factory's draft was returned by the consultant, with the reason and a comment on two questions`() {
        val status = jdbc.queryForObject(
            "select status from assessment.assessment where id = ?::uuid and tenant_id = ?::uuid",
            String::class.java, DEMO_ASSESSMENT, COMPONENTES_AGUEDA,
        )
        assertThat(status).isEqualTo("DRAFT")

        val kinds = jdbc.queryForList(
            "select kind from assessment.review_comment where assessment_id = ?::uuid and tenant_id = ?::uuid",
            String::class.java, DEMO_ASSESSMENT, COMPONENTES_AGUEDA,
        )
        assertThat(kinds).containsOnlyOnce("RETURNED").hasSize(3)

        // A comment points at a control and a question of the assessment's catalogue.
        val catalogue = catalogues.get("nis2-qnrcs", 1)!!
        val questions = catalogue.controls.flatMap { c -> c.questions.map { c.id to it.id } }
        val pointed = jdbc.queryForList(
            "select control_id, question_id from assessment.review_comment " +
                "where assessment_id = ?::uuid and question_id is not null",
            DEMO_ASSESSMENT,
        ).map { it["control_id"] as String to it["question_id"] as String }
        assertThat(pointed).isNotEmpty.isSubsetOf(questions)
    }

    @Test
    fun `the factory's applicability answers match the scope its assessment was started with`() {
        val classification = jdbc.queryForObject(
            "select classification from organization.cncs_qualification where tenant_id = ?::uuid",
            String::class.java,
            COMPONENTES_AGUEDA,
        )
        val scope = jdbc.queryForMap(
            "select nis2_classification, scope_input ->> 'publicBody' as public_body, " +
                "scope_input -> 'nis2' ->> 'entityTypes' as entity_types, " +
                "(scope_input -> 'size' ->> 'employees')::int as employees " +
                "from assessment.assessment where id = ?::uuid",
            DEMO_ASSESSMENT,
        )
        val answers = jdbc.queryForMap(
            "select public_body, array_to_json(nis2_entity_types)::text as entity_types " +
                "from organization.applicability_answers where tenant_id = ?::uuid",
            COMPONENTES_AGUEDA,
        )
        val employees = jdbc.queryForObject(
            "select employees from organization.organization_profile where tenant_id = ?::uuid",
            Int::class.java,
            COMPONENTES_AGUEDA,
        )
        assertThat(scope["nis2_classification"]).isEqualTo(classification)
        assertThat(scope["public_body"]).isEqualTo(answers["public_body"].toString())
        assertThat(scope["entity_types"]).isEqualTo(answers["entity_types"])
        assertThat(scope["employees"]).isEqualTo(employees)
    }

    private fun answers(assessment: String): Map<String, Answer> =
        jdbc.queryForList("select question_id, value from assessment.answer where assessment_id = ?::uuid", assessment)
            .associate { it["question_id"] as String to Answer.valueOf(it["value"] as String) }

    private fun evaluate(assessment: String, evidence: List<Evidence>): Evaluation {
        val row = jdbc.queryForMap(
            "select framework, catalogue_version, max_level from assessment.assessment where id = ?::uuid", assessment,
        )
        val catalogue = catalogues.get(row["framework"] as String, row["catalogue_version"] as Int)!!
        return engine.evaluate(catalogue, row["max_level"] as String, answers(assessment), evidence)
    }

    private fun evidence(controlId: String, strength: String, outcome: String) =
        Evidence(controlId, EvidenceStrength.valueOf(strength), outcome == "SATISFIED", "demo")

    /** The evidence the stored result was computed with. */
    private fun storedEvidence(assessment: String): List<Evidence> {
        val json = jdbc.queryForObject(
            "select evidence::text from assessment.result where assessment_id = ?::uuid", String::class.java, assessment,
        )!!
        val rows = JsonMapper().readTree(json)
        return (0 until rows.size()).map { rows[it] }
            .map { evidence(it["controlId"].asString(), it["strength"].asString(), it["outcome"].asString()) }
    }

    private fun currentEvidence(tenant: UUID): List<Evidence> =
        jdbc.queryForList("select control_id, strength, outcome from assessment.evidence where tenant_id = ?", tenant)
            .map { evidence(it["control_id"] as String, it["strength"] as String, it["outcome"] as String) }

    private fun Evaluation.statuses() = controls.associate { it.controlId to it.status.name }

    @Test
    fun `every seeded result and roadmap is what the engine computes from the seeded answers and evidence`() {
        listOf(VALIDATED_ASSESSMENT, AWAITING_ASSESSMENT, LATICINIOS_ASSESSMENT, ELETRO_ASSESSMENT).forEach { assessment ->
            val computed = evaluate(assessment, storedEvidence(assessment))
            val stored = jdbc.queryForMap(
                "select current_level, coverage, controls::text as controls from assessment.result " +
                    "where assessment_id = ?::uuid",
                assessment,
            )
            val controls = JsonMapper().readTree(stored["controls"] as String)
            assertThat((0 until controls.size()).associate {
                controls[it]["controlId"].asString() to controls[it]["status"].asString()
            }).describedAs(assessment).isEqualTo(computed.statuses())
            assertThat(stored["coverage"] as Double).isEqualTo(computed.coverage)
            assertThat(stored["current_level"]).isEqualTo(computed.currentLevel)

            val planned = jdbc.queryForList(
                "select a.control_id from assessment.roadmap_action a join assessment.roadmap r on r.id = a.roadmap_id " +
                    "where r.assessment_id = ?::uuid and not a.proposed",
                String::class.java, assessment,
            )
            assertThat(planned).containsExactlyInAnyOrderElementsOf(computed.gaps.map { it.controlId })

            val summary = jdbc.queryForMap(
                "select coverage, open_gaps, validated_at from dashboardreports.assessment_summary " +
                    "where assessment_id = ?::uuid",
                assessment,
            )
            assertThat(summary["coverage"] as Double).isEqualTo(computed.coverage)
            assertThat(summary["open_gaps"]).isEqualTo(computed.gaps.size)
            assertThat(summary["validated_at"] != null).isEqualTo(assessment == VALIDATED_ASSESSMENT)
        }
    }

    @Test
    fun `the factory's current state is what the engine computes from the newest evidence, and it differs`() {
        val stored = evaluate(VALIDATED_ASSESSMENT, storedEvidence(VALIDATED_ASSESSMENT)).statuses()
        val now = evaluate(VALIDATED_ASSESSMENT, currentEvidence(DemoPersonas.FACTORY)).statuses()
        val state = jdbc.queryForList(
            "select control_id, status from assessment.control_state where assessment_id = ?::uuid",
            VALIDATED_ASSESSMENT,
        ).associate { it["control_id"] as String to it["status"] as String }

        assertThat(state).allSatisfy { control, status -> assertThat(status).describedAs(control).isEqualTo(now[control]) }
        val changed = now.filter { (control, status) -> stored[control] != status }
        assertThat(state.keys).containsAll(changed.keys)
        // Newly failing and recovered controls both, so the page has something to show either way.
        assertThat(changed.values).contains("GAP").anyMatch { it != "GAP" }
    }

    @Test
    fun `Componentes Agueda has a weekly score history that ends at its dashboard figure and dips once`() {
        val points = jdbc.queryForList(
            "select snapshot_date, coverage from dashboardreports.score_snapshot " +
                "where tenant_id = ?::uuid and framework = 'nis2-qnrcs' order by snapshot_date",
            DemoPersonas.FACTORY.toString(),
        )
        assertThat(points).hasSizeBetween(8, 12)
        val coverage = points.map { it["coverage"] as Double }
        val current = jdbc.queryForObject(
            "select coverage from dashboardreports.assessment_summary where tenant_id = ?::uuid and validated_at is not null",
            Double::class.java, DemoPersonas.FACTORY.toString(),
        )
        assertThat(coverage.last()).isEqualTo(current)
        assertThat(coverage.last()).isGreaterThan(coverage.first())
        assertThat(coverage.zipWithNext().count { (a, b) -> b < a }).describedAs("one dip").isEqualTo(1)
        // The organization that is not validated yet has no history: nothing is invented for it.
        assertThat(
            jdbc.queryForObject(
                "select count(*) from dashboardreports.score_snapshot where tenant_id <> ?::uuid", Long::class.java, DemoPersonas.FACTORY.toString(),
            ),
        ).isZero()
    }

    @Test
    fun `the plan, tasks and notices belong to the demo personas, in mixed states and with overdue work`() {
        val statuses = jdbc.queryForList(
            "select distinct status from assessment.roadmap_action where tenant_id = ?",
            String::class.java, DemoPersonas.FACTORY,
        )
        assertThat(statuses).containsExactlyInAnyOrder("TODO", "IN_PROGRESS", "DONE")
        val people = jdbc.queryForList(
            "select assignee from organization.task union select recipient from notifications.notification " +
                "union select assignee_id from assessment.roadmap_action where assignee_id is not null",
            String::class.java,
        )
        assertThat(personas.subjects).containsAll(people)
        val overdue = jdbc.queryForObject(
            "select count(*) from organization.task where status = 'OPEN' and due_date < current_date",
            Long::class.java,
        )
        assertThat(overdue).isPositive()
    }

    @Test
    fun `the personas' pages answer with the seeded data`() {
        personas.signIn(jwtDecoder, membership, contacts, directory, tenants)
        val factory = DemoPersonas.FACTORY.toString()
        fun read(token: String, path: String, tenant: String? = null): String =
            mvc.get(path) {
                header("Authorization", "Bearer $token")
                tenant?.let { header("X-Alinha-Tenant", it) }
            }.andExpect { status { isOk() } }.andReturn().response.contentAsString
        fun count(body: String, path: String) = JsonPath.read<List<Any>>(body, path).size

        val results = read("officer", "/api/assessment/assessments/$VALIDATED_ASSESSMENT/results")
        assertThat(count(results, "$.liveState.controls")).isPositive()
        assertThat(count(read("officer", "/api/assessment/roadmap"), "$.actions[*]")).isGreaterThan(7)
        assertThat(count(read("officer", "/api/risk-assets/risks"), "$.items")).isEqualTo(4)
        assertThat(count(read("officer", "/api/risk-assets/assets"), "$.items")).isEqualTo(8)
        assertThat(count(read("officer", "/api/organization/tasks"), "$[*]")).isPositive()
        assertThat(count(read("analyst", "/api/organization/tasks/mine"), "$[*]")).isPositive()
        assertThat(count(read("officer", "/api/notifications"), "$.items")).isPositive()
        assertThat(count(read("officer", "/api/external-surface/evidence"), "$[*]")).isPositive()
        assertThat(count(read("officer", "/api/code-repository/evidence"), "$[*]")).isPositive()
        read("officer", "/api/dashboard-reports/summary")

        assertThat(count(read("consultant", "/api/dashboard-reports/portfolio"), "$.items")).isEqualTo(2)
        read("consultant", "/api/assessment/assessments/$AWAITING_ASSESSMENT/results", DemoPersonas.METAL.toString())
        read("consultant", "/api/assessment/roadmap", factory)
    }

    @Test
    fun `three clients wait for the consultant's validation, each with a plan and a notice for Marta`() {
        val waiting = jdbc.queryForList(
            "select a.tenant_id::text from assessment.assessment a " +
                "join dashboardreports.assessment_summary s on s.assessment_id = a.id " +
                "where a.status = 'EVALUATED' and s.validated_at is null",
            String::class.java,
        )
        assertThat(waiting).hasSize(3).doesNotHaveDuplicates().contains(METALURGICA_AVEIRO)
        listOf(LATICINIOS_ASSESSMENT, ELETRO_ASSESSMENT).forEach { assessment ->
            val actions = jdbc.queryForObject(
                "select count(*) from assessment.roadmap_action a join assessment.roadmap r on r.id = a.roadmap_id " +
                    "where r.assessment_id = ?::uuid and a.tenant_id = r.tenant_id",
                Long::class.java, assessment,
            )
            val notices = jdbc.queryForObject(
                "select count(*) from notifications.notification where kind = 'assessment' and recipient = ? " +
                    "and event_key like ?",
                Long::class.java, "5eed0000-0000-4000-8000-000000000003", "AssessmentSubmitted:$assessment:%",
            )
            assertThat(actions).describedAs(assessment).isPositive()
            assertThat(notices).describedAs(assessment).isEqualTo(1)
        }
    }

    @Test
    fun `the factory's open tasks cover overdue, this week and next month for both personas`() {
        fun dueDays(assignee: String) = jdbc.queryForList(
            "select due_date - current_date from organization.task where tenant_id = ?::uuid and assignee = ? " +
                "and status = 'OPEN' and due_date is not null",
            Int::class.java, COMPONENTES_AGUEDA, assignee,
        )
        listOf(ANALYST, RESPONSIBLE).forEach { person ->
            val days = dueDays(person)
            assertThat(days).describedAs(person).anyMatch { (it ?: 0) < 0 }.anyMatch { it in 0..7 }.anyMatch { (it ?: 0) >= 20 }
        }
        val failedCheckTasks = jdbc.queryForList(
            "select t.reference from organization.task t join assessment.control_state c " +
                "on t.reference = 'nis2-qnrcs/' || c.control_id and c.tenant_id = t.tenant_id " +
                "where t.type = 'assessment-control-fix' and t.due_date is not null and c.status = 'GAP' " +
                "and c.task_assigned and t.tenant_id = ?::uuid",
            String::class.java, COMPONENTES_AGUEDA,
        )
        assertThat(failedCheckTasks).contains("nis2-qnrcs/PR.SP-1-B", "nis2-qnrcs/ID.AR-7-S")
    }

    @Test
    fun `the factory has risks with a mitigation cost and date, and a late and a future supplier review`() {
        val costed = jdbc.queryForList(
            "select r.treatment, r.mitigation_due_on is not null as dated, " +
                "exists (select 1 from riskassets.risk_action ra where ra.risk_id = r.id) as linked " +
                "from riskassets.risk r where r.mitigation_cost_eur is not null",
        )
        assertThat(costed).hasSize(3).allSatisfy { row ->
            assertThat(row["treatment"]).isEqualTo("MITIGATE")
            assertThat(row["dated"]).isEqualTo(true)
            assertThat(row["linked"]).isEqualTo(true)
        }
        val reviews = jdbc.queryForList(
            "select next_review_on - current_date from riskassets.asset where type = 'VENDOR' and tenant_id = ?::uuid",
            Int::class.java, COMPONENTES_AGUEDA,
        )
        assertThat(reviews).hasSize(2).anyMatch { (it ?: 0) < 0 }.anyMatch { (it ?: 0) > 0 }
    }

    private fun realmUser(username: String): JsonNode = realm()["users"].first { it["username"].asString() == username }

    private fun realm(): JsonNode = JsonMapper().readTree(Files.readString(repoRoot().resolve("deploy/keycloak/alinha-realm.json")))

    private fun JsonNode.strings(): List<String> = (0 until size()).map { get(it).asString() }

    /** Walks up from the test's working directory to the folder holding `settings.gradle.kts`. */
    private fun repoRoot(): Path =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { it.resolve("settings.gradle.kts").exists() }
}
