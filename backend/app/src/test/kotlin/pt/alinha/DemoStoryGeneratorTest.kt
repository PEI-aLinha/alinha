package pt.alinha

import com.jayway.jsonpath.JsonPath
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationEventPublisher
import org.springframework.http.MediaType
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
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.context.request.RequestContextHolder
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import pt.alinha.DemoPersonas.Companion.FACTORY
import pt.alinha.DemoPersonas.Companion.METAL
import pt.alinha.core.identity.UserDirectory
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.TenantMembership
import pt.alinha.organization.events.ConsultantAssigned
import pt.alinha.pluginapi.EvidenceCollected
import pt.alinha.pluginapi.EvidenceOutcome
import pt.alinha.pluginapi.EvidenceStrength
import pt.alinha.pluginapi.TenantId
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Timestamp
import java.time.LocalDate
import java.util.UUID
import kotlin.io.path.exists

/**
 * Writes `db/demo/R__demo_assessment_story.sql`: everything the demo organizations have that the product derives from
 * the hand-written seed (answers and provider results). It is not invented: this runs the real application with the
 * `demo` profile, submits and validates through the endpoints, follows up the plan, publishes the providers' evidence
 * as the providers do, and exports the rows the real listeners wrote.
 *
 * Skipped unless asked, since it rewrites a source file. Run it after changing the seeded answers or evidence, the
 * catalogue or the engine (DemoSeedIntegrationTest fails then):
 *
 *     DEMO_SEED_WRITE=true ./gradlew :app:test --tests '*DemoStoryGeneratorTest*'
 *
 * A demo database seeded with an earlier version needs `scripts/reset-demo.sh`.
 */
@Testcontainers
@ActiveProfiles("demo")
@DirtiesContext
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "DEMO_SEED_WRITE", matches = "true")
@SpringBootTest(classes = [AlinhaApplication::class])
class DemoStoryGeneratorTest {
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
            registry.add("alinha.assessment.live-state-delay") { "PT0.2S" }
        }

        private const val DRAFT = "de330000-0000-4000-8000-000000000001"
        private const val VALIDATED = "de330000-0000-4000-8000-000000000002"
        private const val AWAITING = "de330000-0000-4000-8000-000000000003"

        /** How long ago the factory's plan and the metalworks' submission happened. */
        private const val FACTORY_DAYS_AGO = 45
        private const val METAL_DAYS_AGO = 3
        private const val FOLLOW_UP_DAYS_AGO = 20

        private val TENANTS = "('$FACTORY', '$METAL')"

        /** The exported tables, in insert order, each with an order that does not depend on random ids. */
        private val TABLES = listOf(
            "assessment.result" to "assessment_id",
            "assessment.roadmap" to "assessment_id",
            "assessment.roadmap_action" to
                "(select r.assessment_id from assessment.roadmap r where r.id = t.roadmap_id), position",
            "assessment.control_state" to "assessment_id, control_id",
            "assessment.evidence" to "tenant_id, provider, control_id, evidence_id",
            "organization.task" to "tenant_id, type, title, assignee",
            "notifications.notification" to "tenant_id, recipient, title, created_at, link",
            "notifications.task_deadline" to "tenant_id, task_type, assignee, due_date",
            "dashboardreports.assessment_summary" to "assessment_id",
            "dashboardreports.evidence_entry" to "tenant_id, provider, evidence_id",
            "dashboardreports.consultant_assignment" to "tenant_id",
        )
    }

    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var tenants: TenantContext
    @Autowired private lateinit var publisher: ApplicationEventPublisher
    @Autowired private lateinit var tx: TransactionTemplate

    @MockitoBean private lateinit var jwtDecoder: JwtDecoder
    @MockitoSpyBean private lateinit var membership: TenantMembership
    @MockitoSpyBean private lateinit var contacts: ConsultantContacts
    @MockitoSpyBean private lateinit var directory: UserDirectory

    private val personas = DemoPersonas.read(repoRoot())

    @Test
    fun `writes the demo story`() {
        personas.signIn(jwtDecoder, membership, contacts, directory, tenants)
        clearDerivedRows()
        // One open assessment per framework: the factory's new draft steps aside while the older one is lived through.
        status(DRAFT, "VALIDATED")
        status(VALIDATED, "DRAFT")
        status(AWAITING, "DRAFT")

        listOf(FACTORY, METAL).forEach { assignConsultant(it) }
        listOf(FACTORY, METAL).forEach { collect(it, run = 1) }
        submit(VALIDATED, "officer")
        submit(AWAITING, "metal-officer")
        validate(VALIDATED)
        settle()
        age(FACTORY, FACTORY_DAYS_AGO)
        age(METAL, METAL_DAYS_AGO)

        status(DRAFT, "DRAFT")
        followUpPlan()
        delegateOneQuestion()
        ageFollowUp()
        collect(FACTORY, run = 2)
        settle()
        ageLatestChanges()
        write(export())
    }

    private fun clearDerivedRows() {
        jdbc.update(
            """delete from riskassets.risk_action where risk_id in
               (select id from riskassets.risk where tenant_id in $TENANTS)""",
        )
        // Children first.
        TABLES.map { it.first }.reversed().forEach { jdbc.update("delete from $it where tenant_id in $TENANTS") }
    }

    private fun status(assessment: String, status: String) {
        jdbc.update("update assessment.assessment set status = ? where id = ?::uuid", status, assessment)
    }

    private fun <T> asTenant(tenant: UUID, block: () -> T) {
        RequestContextHolder.resetRequestAttributes()
        tenants.runAs(TenantId(tenant)) { tx.executeWithoutResult { block() } }
    }

    private fun assignConsultant(tenant: UUID) = asTenant(tenant) {
        publisher.publishEvent(ConsultantAssigned(TenantId(tenant), UUID.randomUUID(), tenant, personas.consultant))
    }

    /** The events a provider publishes for its [run]th seeded collection (UNKNOWN and unmapped checks send none). */
    private fun collect(tenant: UUID, run: Int) {
        val sources = listOf("code-repository" to "coderepository", "external-surface" to "externalsurface")
        sources.forEach { (provider, schema) ->
            val rows = jdbc.queryForList(
                """with runs as (
                       select job_id, dense_rank() over (order by min(collected_at)) as run
                       from $schema.evidence where tenant_id = ? group by job_id
                   )
                   select e.id, e.outcome, array_to_string(e.control_ids, ',') as controls, e.strength, e.collected_at
                   from $schema.evidence e join runs using (job_id)
                   where e.tenant_id = ? and runs.run = ? and e.outcome <> 'UNKNOWN' and cardinality(e.control_ids) > 0
                   order by e.id""",
                tenant, tenant, run,
            )
            if (rows.isEmpty()) return@forEach
            asTenant(tenant) {
                rows.forEach { row ->
                    publisher.publishEvent(
                        EvidenceCollected(
                            tenantId = TenantId(tenant),
                            correlationId = UUID.randomUUID(),
                            occurredAt = (row["collected_at"] as Timestamp).toInstant(),
                            provider = provider,
                            evidenceId = row["id"] as UUID,
                            controlIds = (row["controls"] as String).split(',').toSet(),
                            outcome = if (row["outcome"] == "PASS") EvidenceOutcome.SATISFIED
                            else EvidenceOutcome.NOT_SATISFIED,
                            strength = EvidenceStrength.valueOf(row["strength"] as String),
                        ),
                    )
                }
            }
            settle()
        }
    }

    private fun submit(assessment: String, token: String) {
        mvc.post("/api/assessment/assessments/$assessment/submit") { header("Authorization", "Bearer $token") }
            .andExpect { status { isOk() } }
    }

    private fun validate(assessment: String) {
        mvc.post("/api/assessment/assessments/$assessment/validate") {
            header("Authorization", "Bearer consultant")
            header("X-Alinha-Tenant", "$FACTORY")
        }.andExpect { status { isOk() } }
    }

    /** Waits for the asynchronous listeners (the publication registry) and the debounced live state. */
    private fun settle() {
        val deadline = System.currentTimeMillis() + 30_000
        do {
            Thread.sleep(1_000)
            val pending = jdbc.queryForObject(
                "select count(*) from public.event_publication where completion_date is null", Long::class.java,
            )
            if (pending == 0L) break
            check(System.currentTimeMillis() < deadline) { "$pending listeners did not finish" }
        } while (true)
        Thread.sleep(1_000)
    }

    /** Moves what was just written for [tenant] [days] into the past. */
    private fun age(tenant: UUID, days: Int) {
        val ago = "interval '$days days'"
        listOf(
            "update assessment.result set evaluated_at = evaluated_at - $ago",
            "update assessment.roadmap set generated_at = generated_at - $ago",
            "update assessment.roadmap_action set due_on = due_on - $days",
            "update notifications.notification set created_at = created_at - $ago, read_at = created_at",
            "update dashboardreports.assessment_summary " +
                "set evaluated_at = evaluated_at - $ago, validated_at = validated_at - $ago",
            "update dashboardreports.consultant_assignment set assigned_at = assigned_at - $ago",
        ).forEach { jdbc.update("$it where tenant_id = ?", tenant) }
    }

    /** The plan was followed up some weeks ago: its tasks and notices are not all of this minute. */
    private fun ageFollowUp() {
        val ago = "interval '$FOLLOW_UP_DAYS_AGO days'"
        jdbc.update(
            "update organization.task set assigned_at = assigned_at - $ago, completed_at = completed_at - $ago " +
                "where tenant_id = ?",
            FACTORY,
        )
        jdbc.update(
            "update notifications.notification set created_at = created_at - $ago " +
                "where tenant_id = ? and kind = 'task' and read_at is null",
            FACTORY,
        )
    }

    /** What the newer provider run changed, the day after it. */
    private fun ageLatestChanges() {
        jdbc.update(
            "update assessment.control_state set changed_at = changed_at - interval '1 day' where tenant_id = ?",
            FACTORY,
        )
        jdbc.update(
            "update organization.task set assigned_at = assigned_at - interval '1 day' " +
                "where tenant_id = ? and type = 'assessment-control-fix'",
            FACTORY,
        )
        jdbc.update(
            "update notifications.notification set created_at = created_at - interval '1 day' " +
                "where tenant_id = ? and title like '%deixou de estar%'",
            FACTORY,
        )
    }

    /** Mixed states, both personas as assignees, some dates already past. */
    private fun followUpPlan() {
        val body = mvc.get("/api/assessment/roadmap") { header("Authorization", "Bearer officer") }
            .andExpect { status { isOk() } }.andReturn().response.contentAsString
        val actions: List<String> = JsonPath.read(body, "$.actions[*].id")
        val today = LocalDate.now()
        val plan = listOf(
            Triple("done", personas.analyst, null),
            Triple("done", personas.officer, null),
            Triple("in-progress", personas.analyst, today.minusDays(12)),
            Triple("in-progress", personas.officer, today.minusDays(4)),
            Triple("in-progress", personas.analyst, today.plusDays(10)),
            Triple("todo", personas.officer, today.plusDays(21)),
            Triple("todo", personas.analyst, today.minusDays(2)),
        )
        actions.zip(plan).forEach { (action, step) ->
            val (status, assignee, due) = step
            val dueDate = due?.let { """, "dueDate": "$it"""" }.orEmpty()
            // A done action keeps the task it had: assigned first, then done.
            val states = if (status == "done") listOf("in-progress", "done") else listOf(status)
            states.forEach { state ->
                mvc.put("/api/assessment/roadmap/actions/$action/progress") {
                    header("Authorization", "Bearer officer")
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"status": "$state", "assigneeId": "$assignee"$dueDate}"""
                }.andExpect { status { isOk() } }
            }
            settle()
        }
    }

    private fun delegateOneQuestion() {
        mvc.put("/api/assessment/assessments/$DRAFT/delegations/PR.GA-3-B-Q1") {
            header("Authorization", "Bearer officer")
            contentType = MediaType.APPLICATION_JSON
            content = """{"assigneeId": "${personas.analyst}", "dueDate": "${LocalDate.now().plusDays(5)}"}"""
        }.andExpect { status { isOk() } }
        settle()
    }

    /**
     * The rows as inserts: times and dates relative to when the seed runs, and random ids replaced by fixed ones, so a
     * new generation only differs where the story does.
     */
    private fun export(): String {
        var sql = ""
        val ids = linkedSetOf<String>()
        // One transaction, so `now()` is the same for every row.
        tx.executeWithoutResult {
            sql = TABLES.joinToString("") { (table, order) -> inserts(table, order) }
            TABLES.forEach { (table, order) ->
                val column = if (table == "notifications.task_deadline") "task_id" else "id"
                if (table != "notifications.task_deadline") {
                    ids += jdbc.queryForList(
                        "select $column::text from $table t where tenant_id in $TENANTS order by $order",
                        String::class.java,
                    ).filterNotNull()
                }
            }
        }
        return ids.foldIndexed(sql) { index, text, id ->
            text.replace(id, "de3a0000-0000-4000-8000-%012d".format(index + 1))
        }
    }

    private fun inserts(table: String, order: String): String {
        val (schema, name) = table.split('.')
        val columns = jdbc.queryForList(
            """select column_name, data_type from information_schema.columns
               where table_schema = ? and table_name = ? order by ordinal_position""",
            schema, name,
        ).map { it["column_name"] as String to it["data_type"] as String }
        val values = columns.joinToString(" || ', ' || ") { (column, type) ->
            when (type) {
                // `format` writes a null argument as empty text, so null needs its own branch.
                "timestamp with time zone" ->
                    "case when $column is null then 'null' else format('now() - interval ''%s seconds''', " +
                        "floor(extract(epoch from now() - $column))::bigint) end"
                "date" ->
                    "case when $column is null then 'null' " +
                        "else format('current_date + (%s)', $column - current_date) end"
                else -> "quote_nullable($column::text)"
            }
        }
        val rows = jdbc.queryForList(
            "select $values from $table t where tenant_id in $TENANTS order by $order", String::class.java,
        )
        if (rows.isEmpty()) return ""
        return "\ninsert into $table (${columns.joinToString { it.first }}) values\n" +
            rows.joinToString(",\n") { "    ($it)" } + "\non conflict do nothing;\n"
    }

    private fun write(inserts: String) {
        val header = """
            |-- GENERATED by DemoStoryGeneratorTest. Do not edit: run it again (see the test).
            |--
            |-- What the real product derived from R__demo_assessment.sql and R__demo_providers.sql: the Compliance
            |-- Engine's results and roadmaps, the plan's follow-up, the current state after the newer provider runs,
            |-- tasks, in-app notifications and dashboard read models. Loaded only with the `demo` profile; same RNF04
            |-- exception as R__demo_organization_profiles.sql. Times are relative to when the seed runs.
            |""".trimMargin()
        Files.writeString(
            repoRoot().resolve("backend/app/src/main/resources/db/demo/R__demo_assessment_story.sql"), header + inserts,
        )
    }

    private fun repoRoot(): Path =
        generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { it.resolve("settings.gradle.kts").exists() }
}
