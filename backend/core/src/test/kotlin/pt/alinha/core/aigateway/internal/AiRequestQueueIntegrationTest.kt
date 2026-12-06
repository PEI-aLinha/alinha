package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.core.aigateway.AiDraftFailed
import pt.alinha.core.aigateway.AiDraftFailure
import pt.alinha.core.aigateway.AiDraftReady
import pt.alinha.core.aigateway.AiDraftStatus
import pt.alinha.core.aigateway.AiDrafts
import pt.alinha.core.aigateway.AiGateway
import pt.alinha.core.aigateway.AiRequest
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.aigateway.ClientData
import pt.alinha.core.aigateway.ClientDataKind
import pt.alinha.core.audit.internal.AuditDatabase
import pt.alinha.core.compliance.Catalogue
import pt.alinha.core.compliance.Control
import pt.alinha.core.compliance.ControlStatus
import pt.alinha.core.compliance.Requirement
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.TenantId
import java.util.UUID

/** Drafts queued with requestDraft and sent by the retrier (#35), on the audit tests' PostgreSQL. */
@SpringBootTest(
    classes = [AiProvenanceTestApplication::class],
    webEnvironment = SpringBootTest.WebEnvironment.NONE,
    properties = ["alinha.ai-service.retry.max-attempts=2", "alinha.frameworks.dir=../../frameworks"],
)
@RecordApplicationEvents
class AiRequestQueueIntegrationTest {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun datasource(registry: DynamicPropertyRegistry) = AuditDatabase.register(registry)

        const val PERSON = "Rui Componentes"
    }

    @Autowired private lateinit var gateway: AiGateway
    @Autowired private lateinit var drafts: AiDrafts
    @Autowired private lateinit var retrier: AiRequestRetrier
    @Autowired private lateinit var stub: StubAiService
    @Autowired private lateinit var tenants: TenantContext
    @Autowired private lateinit var tx: TransactionTemplate
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var events: ApplicationEvents

    private val tenantA = TenantId(UUID.randomUUID())
    private val tenantB = TenantId(UUID.randomUUID())

    private fun request(tenant: TenantId = tenantA) = AiRequest(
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
        clientData = listOf(ClientData(tenant, ClientDataKind.PROFILE, mapOf("responsible" to PERSON))),
        personalData = setOf(PERSON),
    )

    @BeforeEach
    fun clean() {
        jdbc.update("delete from core.ai_request")
        stub.requests.clear()
        stub.response = { StubAiService.validDraft(actionIds = StubAiService.actionIds(it)) }
    }

    private fun queue(
        entityId: String = "assessment-1",
        tenant: TenantId = tenantA,
        aiRequest: AiRequest = request(tenant),
    ): UUID =
        tenants.runAs(tenant) {
            tx.execute { gateway.requestDraft(aiRequest, "assessment", "assessment", entityId) }!!
        }

    /** The same request with another person in the profile, so its body differs. */
    private fun changed(): AiRequest = request().copy(
        clientData = listOf(ClientData(tenantA, ClientDataKind.PROFILE, mapOf("sector" to "saúde"))),
    )

    private val repository by lazy { AiRequestRepository(JdbcClient.create(jdbc)) }

    private fun requestRows(): Long = jdbc.queryForObject("select count(*) from core.ai_request", Long::class.java)!!

    private fun requestedAudits(): Long = jdbc.queryForObject(
        "select count(*) from audit.audit_event where action = ?",
        Long::class.java,
        DefaultAiGateway.DRAFT_REQUESTED,
    )!!

    private fun row(id: UUID): Map<String, Any?> = jdbc.queryForMap(
        "select status, failures, body::text as body, failure, last_error, next_attempt_at > now() as waiting " +
            "from core.ai_request where id = ?",
        id,
    )

    private fun makeDue(id: UUID) = jdbc.update("update core.ai_request set next_attempt_at = now() where id = ?", id)

    private fun audit(id: UUID, action: String): Long = jdbc.queryForObject(
        "select count(*) from audit.audit_event where entity_id = ? and action = ?",
        Long::class.java,
        id.toString(),
        action,
    )!!

    private fun unavailable(code: String?, status: Int? = 503) {
        stub.response = { throw AiServiceUnavailableException(status, code) }
    }

    @Test
    fun `requestDraft refuses more actions than the AI Service takes, and queues nothing`() {
        val ids = (1..101).map { "C-$it" }
        val tooMany = request().let {
            it.copy(
                catalogue = it.catalogue.copy(
                    controls = ids.map { id -> Control(id, "Controlo", BASIC, false, emptyList(), emptyList()) },
                    requirements = emptyList(),
                ),
                evaluation = evaluationOf(ids.associateWith { ControlStatus.GAP }),
            )
        }

        val auditsBefore = requestedAudits()

        val e = assertThrows<IllegalArgumentException> { queue(aiRequest = tooMany) }

        assertThat(e.message).contains("more than 100 actions")
        assertThat(requestRows()).isZero()
        assertThat(requestedAudits()).isEqualTo(auditsBefore)
    }

    @Test
    fun `requestDraft stores only the redacted request and audits it`() {
        val id = queue()

        val stored = row(id)
        assertThat(stored["status"]).isEqualTo("pending")
        assertThat(stored["body"] as String).contains("\"roadmap\"").doesNotContain(PERSON)
        assertThat(audit(id, DefaultAiGateway.DRAFT_REQUESTED)).isEqualTo(1)
        assertThat(stub.requests).isEmpty()
    }

    @Test
    fun `asking again while a request is open returns the same id`() {
        assertThat(queue()).isEqualTo(queue())
        assertThat(queue("assessment-2")).isNotEqualTo(queue())
    }

    @Test
    fun `asking again writes no second request row nor audit entry`() {
        val id = queue()
        val audits = requestedAudits()

        queue()
        queue()

        assertThat(requestRows()).isEqualTo(1)
        assertThat(audit(id, DefaultAiGateway.DRAFT_REQUESTED)).isEqualTo(1)
        assertThat(requestedAudits()).isEqualTo(audits)
    }

    @Test
    fun `asking again while pending sends the new context, so the draft is not for stale data`() {
        val id = queue()
        val before = row(id)["body"] as String

        assertThat(queue(aiRequest = changed())).isEqualTo(id)

        val after = row(id)["body"] as String
        assertThat(after).isNotEqualTo(before).contains("saúde")
        assertThat(audit(id, DefaultAiGateway.DRAFT_REQUESTED)).isEqualTo(2)
        retrier.runOnce()
        assertThat(stub.requests.single().toString()).contains("saúde")
    }

    @Test
    fun `asking again while running with a new context queues it again, and the old run cannot finish it`() {
        val id = queue()
        val stale = tx.execute { repository.claimDue(60_000) }!!

        assertThat(queue(aiRequest = changed())).isEqualTo(id)

        assertThat(repository.complete(id, stale.claim, "{}")).isFalse()
        assertThat(row(id)).containsEntry("status", "pending")
        assertThat(audit(id, DefaultAiGateway.DRAFT_REQUESTED)).isEqualTo(2)
        retrier.runOnce()
        assertThat(stub.requests.single().toString()).contains("saúde")
    }

    @Test
    fun `asking again while running with the same context leaves the run alone`() {
        val id = queue()
        val run = tx.execute { repository.claimDue(60_000) }!!

        assertThat(queue()).isEqualTo(id)

        assertThat(row(id)).containsEntry("status", "running")
        assertThat(audit(id, DefaultAiGateway.DRAFT_REQUESTED)).isEqualTo(1)
        assertThat(tx.execute { repository.retryLater(id, run.claim, "error", 0, false) }).isTrue()
    }

    @Test
    fun `when the caller's transaction rolls back nothing is queued nor audited`() {
        val audits = requestedAudits()

        tenants.runAs(tenantA) {
            tx.executeWithoutResult { status ->
                gateway.requestDraft(request(), "assessment", "assessment", "assessment-1")
                status.setRollbackOnly()
            }
        }

        assertThat(requestRows()).isZero()
        assertThat(requestedAudits()).isEqualTo(audits)
    }

    @Test
    fun `requestDraft outside a transaction throws`() {
        assertThrows<IllegalTransactionStateException> {
            tenants.runAs(tenantA) { gateway.requestDraft(request(), "assessment", "assessment", "a-1") }
        }
    }

    @Test
    fun `a sent draft is stored, audited with its provenance and announced`() {
        val id = queue()

        assertThat(retrier.runOnce()).isEqualTo(1)

        val stored = row(id)
        assertThat(stored["status"]).isEqualTo("completed")
        assertThat(stored["body"]).isNull()
        assertThat(stub.requests.single().toString()).doesNotContain(PERSON)
        assertThat(audit(id, DefaultAiGateway.DRAFT_CREATED)).isEqualTo(1)
        val ready = events.stream(AiDraftReady::class.java).toList().single()
        assertThat(ready.requestId).isEqualTo(id)
        assertThat(ready.tenantId).isEqualTo(tenantA)
        assertThat(ready.requestedBy).isEqualTo("assessment")

        val found = tenants.runAs(tenantA) { drafts.find(id, "assessment") }!!
        assertThat(found.status).isEqualTo(AiDraftStatus.COMPLETED)
        assertThat(found.draft!!.sources).containsExactly(StubAiService.SOURCE)
        assertThat(found.draft!!.aiGenerated).isTrue()
        // A draft read back from the queue was checked by the gateway, so its provenance can go with the plugin's row.
        tenants.runAs(tenantA) {
            tx.executeWithoutResult { gateway.recordProvenance(found.draft!!, AiTask.ROADMAP, "roadmap", "r-1") }
        }
    }

    @Test
    fun `the items of a queued draft are stored and read back (#208)`() {
        stub.response = { StubAiService.validDraft(actionIds = StubAiService.actionIds(it)) }
        val id = queue()

        retrier.runOnce()

        val draft = tenants.runAs(tenantA) { drafts.find(id, "assessment") }!!.draft!!
        assertThat(draft.items.map { it.actionId to it.rank }).containsExactly("C-1" to 1)
        assertThat(draft.items.single().sources).containsExactly(StubAiService.SOURCE)
    }

    @Test
    fun `another tenant cannot read the request`() {
        val id = queue()

        assertThat(tenants.runAs(tenantB) { drafts.find(id, "assessment") }).isNull()
    }

    @Test
    fun `another plugin of the same tenant cannot read the request`() {
        val id = queue()
        retrier.runOnce()

        assertThat(tenants.runAs(tenantA) { drafts.find(id, "risk-assets") }).isNull()
        assertThat(tenants.runAs(tenantA) { drafts.find(id, "assessment") }).isNotNull()
    }

    @Test
    fun `an unavailable AI Service is retried later, then the request fails`() {
        unavailable("unreachable", status = null)
        val id = queue()

        retrier.runOnce()
        assertThat(row(id)).containsEntry("status", "pending").containsEntry("failures", 1).containsEntry("waiting", true)
        assertThat(retrier.runOnce()).isZero() // not due yet

        makeDue(id)
        retrier.runOnce()

        assertThat(row(id)).containsEntry("status", "failed").containsEntry("failure", "UNAVAILABLE")
            .containsEntry("failures", 2)
        assertThat(row(id)["body"]).isNull()
        assertThat(events.stream(AiDraftFailed::class.java).toList().single().failure).isEqualTo(AiDraftFailure.UNAVAILABLE)
        assertThat(audit(id, DefaultAiGateway.DRAFT_FAILED)).isEqualTo(1)
    }

    @Test
    fun `a request comes through once the AI Service is back`() {
        unavailable(null)
        val id = queue()
        retrier.runOnce()

        stub.response = { StubAiService.validDraft(actionIds = StubAiService.actionIds(it)) }
        makeDue(id)
        retrier.runOnce()

        assertThat(row(id)).containsEntry("status", "completed").containsEntry("failures", 1)
    }

    @Test
    fun `an open circuit is waited for without counting a failure`() {
        unavailable("circuit_open", status = null)
        val id = queue()

        repeat(3) {
            makeDue(id)
            retrier.runOnce()
        }

        assertThat(row(id)).containsEntry("status", "pending").containsEntry("failures", 0)
            .containsEntry("last_error", "circuit_open")
    }

    @Test
    fun `finished requests older than the retention are deleted, open and recent ones stay (#318)`() {
        val old = queue("old")
        retrier.runOnce()
        val recent = queue("recent")
        retrier.runOnce()
        val open = queue("open")
        jdbc.update("update core.ai_request set finished_at = now() - interval '181 days' where id = ?", old)
        jdbc.update("update core.ai_request set created_at = now() - interval '200 days' where id = ?", open)

        val deleted = AiRequestRetention(org.springframework.jdbc.core.simple.JdbcClient.create(jdbc), AiServiceProperties()).purgeOnce()

        assertThat(deleted).isEqualTo(1)
        assertThat(jdbc.queryForObject("select count(*) from core.ai_request where id = ?", Long::class.java, old)).isZero()
        assertThat(row(recent)).containsEntry("status", "completed")
        assertThat(row(open)).containsEntry("status", "pending")
    }

    @Test
    fun `a 429 waits the time the AI Service asked, without counting a failure (#318)`() {
        stub.response = { throw AiServiceUnavailableException(429, "rate_limited", java.time.Duration.ofMinutes(5)) }
        val id = queue()

        retrier.runOnce()

        assertThat(row(id)).containsEntry("status", "pending").containsEntry("failures", 0)
            .containsEntry("last_error", "rate_limited").containsEntry("waiting", true)
        assertThat(jdbc.queryForObject(
            "select next_attempt_at > now() + interval '4 minutes' from core.ai_request where id = ?", Boolean::class.java, id,
        )).isTrue()
    }

    @Test
    fun `a circuit kept open past the deadline fails the request as unavailable`() {
        unavailable("circuit_open", status = null)
        val id = queue()
        jdbc.update("update core.ai_request set created_at = now() - interval '2 hours' where id = ?", id)

        retrier.runOnce()

        assertThat(row(id)).containsEntry("status", "failed").containsEntry("failure", "UNAVAILABLE")
            .containsEntry("failures", 0).containsEntry("last_error", "circuit_open")
        assertThat(events.stream(AiDraftFailed::class.java).toList().single().failure).isEqualTo(AiDraftFailure.UNAVAILABLE)
    }

    @Test
    fun `without an AI Service the request fails at once`() {
        unavailable("not_configured", status = null)
        val id = queue()

        retrier.runOnce()

        assertThat(row(id)).containsEntry("status", "failed").containsEntry("failure", "NOT_CONFIGURED")
        val found = tenants.runAs(tenantA) { drafts.find(id, "assessment") }!!
        assertThat(found.failure).isEqualTo(AiDraftFailure.NOT_CONFIGURED)
        assertThat(found.draft).isNull()
    }

    @Test
    fun `a draft that fails the checks is not retried`() {
        stub.response = { StubAiService.validDraft(sources = emptyList()) }
        val id = queue()

        retrier.runOnce()

        assertThat(row(id)).containsEntry("status", "failed").containsEntry("failure", "REJECTED")
        assertThat(stub.requests).hasSize(1)
    }

    @Test
    fun `a run whose lease ended is taken again as a failure, and the old run cannot finish it`() {
        val id = queue()
        val stale = tx.execute { repository.claimDue(0) }!! // lease over at once, as if its instance died

        assertThat(retrier.runOnce()).isEqualTo(1)

        assertThat(row(id)).containsEntry("status", "completed").containsEntry("failures", 1)
        assertThat(repository.complete(id, stale.claim, "{}")).isFalse()
    }

    @Test
    fun `a request whose runs keep being lost fails at max-attempts without another call`() {
        val id = queue()
        repeat(2) { tx.execute { repository.claimDue(0) } } // two lost runs: the second take-back is one failure

        assertThat(retrier.runOnce()).isEqualTo(1) // the third take-back reaches max-attempts (2)

        assertThat(row(id)).containsEntry("status", "failed").containsEntry("failure", "UNAVAILABLE")
            .containsEntry("failures", 2).containsEntry("last_error", "lease_expired")
        assertThat(stub.requests).isEmpty()
        assertThat(audit(id, DefaultAiGateway.DRAFT_FAILED)).isEqualTo(1)
    }

    @Test
    fun `a queued body the gateway will not send fails at once as an invalid request, without a call`() {
        val legacy = queue("assessment-legacy") // queued before context.actions existed
        jdbc.update("update core.ai_request set body = body #- '{context,actions}' where id = ?", legacy)
        val unknownTask = queue("assessment-unknown-task")
        jdbc.update("update core.ai_request set body = jsonb_set(body, '{task}', '\"summary\"') where id = ?", unknownTask)

        assertThat(retrier.runOnce()).isEqualTo(2)

        listOf(legacy, unknownTask).forEach { id ->
            assertThat(row(id)).containsEntry("status", "failed").containsEntry("failure", "REJECTED")
                .containsEntry("last_error", "invalid_request").containsEntry("body", null)
            assertThat(audit(id, DefaultAiGateway.DRAFT_FAILED)).isEqualTo(1)
        }
        assertThat(stub.requests).isEmpty()
        assertThat(events.stream(AiDraftFailed::class.java).filter { it.failure == AiDraftFailure.REJECTED }).hasSize(2)
    }

    @Test
    fun `nothing due means an empty round`() {
        assertThat(retrier.runOnce()).isZero()
    }
}
