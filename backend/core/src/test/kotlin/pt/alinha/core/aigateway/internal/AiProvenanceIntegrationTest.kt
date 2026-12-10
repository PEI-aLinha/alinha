package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiGateway
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AiRequest
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.compliance.Catalogue
import pt.alinha.core.compliance.Control
import pt.alinha.core.compliance.ControlStatus
import pt.alinha.core.compliance.Requirement
import pt.alinha.core.audit.internal.AuditActor
import pt.alinha.core.audit.internal.AuditDatabase
import pt.alinha.core.audit.internal.AuditEventEntity
import pt.alinha.core.audit.internal.JpaAuditTrail
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.internal.HibernateTenantResolver
import pt.alinha.core.tenant.internal.JwtTenantContext
import pt.alinha.core.tenant.internal.ScopedCorrelationContext
import pt.alinha.pluginapi.TenantId
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/** The gateway's beans (queue and retrier included), with the stub instead of the HTTP client, on the audit tests' PostgreSQL. */
@SpringBootConfiguration
@EnableAutoConfiguration
// This class lives in aigateway.internal, whose conversation package has JPA repositories too; audit rows are JPA.
@EntityScan(basePackageClasses = [AuditEventEntity::class, pt.alinha.core.aigateway.internal.conversation.Conversation::class])
@Import(
    JwtTenantContext::class,
    HibernateTenantResolver::class,
    AuditActor::class,
    JpaAuditTrail::class,
    AiGatewayConfig::class,
    AiContextBuilder::class,
    QuestionContextBuilder::class,
    CatalogueRegistry::class,
    Redactor::class,
    AiContractValidator::class,
    AiOutputChecks::class,
    StubAiService::class,
    DefaultAiGateway::class,
    AiRequestRepository::class,
    DbAiDrafts::class,
    AiRequestRetrier::class,
    ScopedCorrelationContext::class,
)
class AiProvenanceTestApplication {
    @org.springframework.context.annotation.Bean
    fun organizationContext(): OrganizationContextCollector = noOrganizationContext()
}

// No mock web environment: it binds a fake request to the test thread, and runAs refuses to run inside one.
@SpringBootTest(
    classes = [AiProvenanceTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = ["alinha.frameworks.dir=../../frameworks"],
)
class AiProvenanceIntegrationTest {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun datasource(registry: DynamicPropertyRegistry) = AuditDatabase.register(registry)
    }

    @Autowired private lateinit var gateway: AiGateway
    @Autowired private lateinit var tenants: TenantContext
    @Autowired private lateinit var tx: TransactionTemplate
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val tenantA = TenantId(UUID.randomUUID())

    /** Provenance is only recorded for a draft the gateway itself returned (alinha#237); asked for before any transaction. */
    private lateinit var draft: AiDraft

    private val request = AiRequest(
        task = AiTask.ROADMAP,
        catalogue = Catalogue(
            framework = "nis2-qnrcs",
            version = 1,
            title = "NIS2",
            sources = emptyList(),
            requirements = listOf(Requirement("R-1", "Regulamento 756/2026, anexos I e III, GR.CO-3", "Texto.", listOf("C-1"))),
            controls = listOf(Control("C-1", "Requisitos legais conhecidos", BASIC, false, emptyList(), emptyList())),
        ),
        evaluation = evaluationOf(mapOf("C-1" to ControlStatus.GAP)),
    )

    @BeforeEach
    fun businessTable() {
        jdbc.execute("create table if not exists public.business_fixture (id uuid primary key)")
        draft = tenants.runAs(tenantA) { gateway.draft(request) }
    }

    private fun count(sql: String, id: UUID): Long = jdbc.queryForObject(sql, Long::class.java, id.toString())!!

    private fun auditRows(id: UUID) = count("select count(*) from audit.audit_event where entity_id = ?", id)

    private fun businessRows(id: UUID) = count("select count(*) from public.business_fixture where id = ?::uuid", id)

    @Test
    fun `provenance is written with the business row when the transaction commits`() {
        val id = UUID.randomUUID()

        tenants.runAs(tenantA) {
            tx.executeWithoutResult {
                jdbc.update("insert into public.business_fixture (id) values (?)", id)
                gateway.recordProvenance(draft, AiTask.ROADMAP, "roadmap", id.toString())
            }
        }

        val row = jdbc.queryForMap(
            """select tenant_id, action, entity_type, details::text as details, ai_model, ai_prompt_version,
                      ai_sources::text as ai_sources, ai_generated_at
               from audit.audit_event where entity_id = ?""",
            id.toString(),
        )
        assertThat(row["tenant_id"]).isEqualTo(tenantA.value)
        assertThat(row["action"]).isEqualTo("ai.draft.created")
        assertThat(row["entity_type"]).isEqualTo("roadmap")
        assertThat(row["details"] as String).contains("\"task\"").contains("\"roadmap\"").doesNotContain("Rascunho")
        assertThat(row["ai_model"]).isEqualTo("stub")
        assertThat(row["ai_prompt_version"]).isEqualTo("roadmap.v2")
        assertThat(row["ai_sources"] as String).contains(StubAiService.SOURCE)
        assertThat((row["ai_generated_at"] as Timestamp).toInstant()).isEqualTo(draft.generatedAt)
        assertThat(businessRows(id)).isEqualTo(1)
    }

    /**
     * PR #353: the assistant chat stored an answer and recorded its provenance in one transaction, and the real gateway
     * refused every answer `ask()` returned, so each send was a 500 after the AI call. The tests stubbed the gateway.
     */
    @Test
    fun `an answer ask() returned gets provenance in the caller's transaction`() {
        val id = UUID.randomUUID()
        val answer = tenants.runAs(tenantA) { gateway.ask(AiQuestionRequest("Que medidas de segurança tenho de tomar?")) }

        tenants.runAs(tenantA) {
            tx.executeWithoutResult {
                jdbc.update("insert into public.business_fixture (id) values (?)", id)
                gateway.recordProvenance(answer, AiTask.QUESTION, "conversation", id.toString())
            }
        }

        assertThat(auditRows(id)).isEqualTo(1)
        assertThat(businessRows(id)).isEqualTo(1)
        // Still only for the tenant it was asked for.
        assertThrows<IllegalArgumentException> {
            tenants.runAs(TenantId(UUID.randomUUID())) {
                tx.executeWithoutResult { gateway.recordProvenance(answer, AiTask.QUESTION, "conversation", id.toString()) }
            }
        }
    }

    @Test
    fun `nothing is written when the transaction rolls back`() {
        val id = UUID.randomUUID()

        assertThrows<IllegalStateException> {
            tenants.runAs(tenantA) {
                tx.executeWithoutResult {
                    jdbc.update("insert into public.business_fixture (id) values (?)", id)
                    gateway.recordProvenance(draft, AiTask.ROADMAP, "roadmap", id.toString())
                    error("business rule failed")
                }
            }
        }

        assertThat(auditRows(id)).isZero()
        assertThat(businessRows(id)).isZero()
    }

    @Test
    fun `outside a transaction it throws`() {
        val id = UUID.randomUUID()

        assertThrows<IllegalTransactionStateException> {
            tenants.runAs(tenantA) { gateway.recordProvenance(draft, AiTask.ROADMAP, "roadmap", id.toString()) }
        }
        assertThat(auditRows(id)).isZero()
    }
}
