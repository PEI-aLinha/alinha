package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.context.ApplicationEventPublisher
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiRequest
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.audit.AiProvenance
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.compliance.Catalogue
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.core.compliance.Control
import pt.alinha.core.compliance.ControlEvaluation
import pt.alinha.core.compliance.ControlStatus.GAP
import pt.alinha.core.compliance.DomainEvaluation
import pt.alinha.core.compliance.Evaluation
import pt.alinha.core.compliance.Gap
import pt.alinha.core.compliance.GapReason
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

/** A roadmap or explanation over more than [ACTIONS_PER_BATCH] actions is drafted in batches sent at the same time. */
class DefaultAiGatewayBatchTest {
    private val json = JsonMapper.builder().build()
    private val tenant = TenantId(UUID.randomUUID())
    private val stub = StubAiService()
    private val tenants = object : TenantContext {
        override fun current(): TenantId = tenant
        override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
        override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
    }
    private val registry =
        CatalogueRegistry("../../frameworks", ApplicationEventPublisher {}, TransactionOperations.withoutTransaction())
            .apply { onStartup() }
    private val gateway = DefaultAiGateway(
        tenants,
        AiContextBuilder(tenants),
        QuestionContextBuilder(registry, noOrganizationContext()),
        Redactor(),
        AiContractValidator(json),
        stub,
        AiOutputChecks(AiContractValidator(json), KnownSources(setOf(StubAiService.SOURCE))),
        NoBatchAudit,
        // draft() never touches the queue: a data source that is never connected is enough.
        AiRequestRepository(JdbcClient.create(DriverManagerDataSource())),
        AiServiceProperties(),
    )

    private fun ids(n: Int) = (1..n).map { "C-%03d".format(it) }

    /** A roadmap request over a synthetic catalogue whose controls [ids] are all gaps. */
    private fun requestFor(ids: List<String>, task: AiTask = AiTask.ROADMAP) = AiRequest(
        task = task,
        catalogue = Catalogue(
            framework = "nis2-qnrcs",
            version = 1,
            title = "NIS2",
            sources = emptyList(),
            requirements = emptyList(),
            controls = ids.map { Control(it, "Controlo $it", BASIC, false, emptyList(), emptyList()) },
        ),
        evaluation = evaluationOf(ids.associateWith { GAP }),
    )

    @Test
    fun `a roadmap of 153 gaps is drafted in 7 calls of at most 25 actions`() {
        val draft = gateway.draft(requestFor(ids(153)))

        assertThat(stub.requests).hasSize(7)
        assertThat(stub.requests).allMatch { StubAiService.actionIds(it).size <= ACTIONS_PER_BATCH }
        assertThat(stub.requests.flatMap { StubAiService.actionIds(it) }).containsExactlyInAnyOrderElementsOf(ids(153))
        assertThat(draft.items).hasSize(153)
        assertThat(draft.items.map { it.rank }).isEqualTo((1..153).toList())
        assertThat(draft.items.map { it.actionId }).isEqualTo(ids(153))
        assertThat(draft.aiGenerated).isTrue()
    }

    @Test
    fun `an explanation of 60 gaps is drafted in 3 calls, unranked`() {
        stub.response = { body ->
            val draft = StubAiService.validDraft(actionIds = StubAiService.actionIds(body))
            draft + ("items" to (draft["items"] as List<*>).map { (it as Map<*, *>) - "rank" })
        }

        val draft = gateway.draft(requestFor(ids(60), AiTask.EXPLANATION))

        assertThat(stub.requests).hasSize(3).allMatch { it["task"] == "explanation" }
        assertThat(draft.items.map { it.actionId }).isEqualTo(ids(60))
        assertThat(draft.items).allMatch { it.rank == null }
    }

    @Test
    fun `25 gaps are one call`() {
        val draft = gateway.draft(requestFor(ids(25)))

        assertThat(stub.requests).hasSize(1)
        assertThat(draft.items.map { it.rank }).isEqualTo((1..25).toList())
    }

    @Test
    fun `26 gaps are two calls of 13`() {
        val draft = gateway.draft(requestFor(ids(26)))

        assertThat(stub.requests.map { StubAiService.actionIds(it).size }).containsExactly(13, 13)
        assertThat(draft.items.map { it.rank }).isEqualTo((1..26).toList())
    }

    @Test
    fun `the batches run at the same time`() {
        val inFlight = CountDownLatch(7)
        stub.response = { body ->
            inFlight.countDown()
            check(inFlight.await(5, SECONDS)) { "the batches were not all in flight together" }
            StubAiService.validDraft(actionIds = StubAiService.actionIds(body))
        }

        assertThat(gateway.draft(requestFor(ids(153))).items).hasSize(153)
    }

    @Test
    fun `one failing batch fails the whole draft`() {
        stub.response = { body ->
            val sent = StubAiService.actionIds(body)
            if ("C-100" in sent) throw AiServiceUnavailableException(504, "provider_timeout")
            StubAiService.validDraft(actionIds = sent)
        }

        val e = assertThrows<AiServiceUnavailableException> { gateway.draft(requestFor(ids(153))) }

        assertThat(e.status).isEqualTo(504)
        assertThat(e.code).isEqualTo("provider_timeout")
        assertThat(stub.requests).hasSize(7) // every batch ran to its end; none was left running
    }

    @Test
    fun `when several batches fail, the first batch's exception is thrown`() {
        stub.response = { body ->
            val sent = StubAiService.actionIds(body)
            when {
                "C-001" in sent -> {
                    Thread.sleep(200) // fails last, yet comes first in batch order
                    throw AiServiceUnavailableException(503, "first")
                }
                "C-153" in sent -> throw AiServiceUnavailableException(504, "last")
                else -> StubAiService.validDraft(actionIds = sent)
            }
        }

        val e = assertThrows<AiServiceUnavailableException> { gateway.draft(requestFor(ids(153))) }

        assertThat(e.code).isEqualTo("first")
        assertThat(e.suppressed.map { (it as AiServiceUnavailableException).code }).containsExactly("last")
    }

    @Test
    fun `a rejected batch answer rejects the whole draft`() {
        stub.response = { body ->
            StubAiService.validDraft(actionIds = StubAiService.actionIds(body) - "C-050")
        }

        assertThrows<AiDraftRejectedException> { gateway.draft(requestFor(ids(153))) }
    }

    @Test
    fun `send batches a stored body`() {
        val stored = gateway.prepare(requestFor(ids(60)))

        val draft = gateway.send(stored, tenant)

        assertThat(stub.requests).hasSize(3)
        assertThat(draft.items).hasSize(60)
        assertThat(draft.items.map { it.rank }).isEqualTo((1..60).toList())
    }

    @Test
    fun `200 actions are sent, in 8 calls`() {
        assertThat(gateway.draft(requestFor(ids(200))).items).hasSize(200)
        assertThat(stub.requests).hasSize(8)
    }

    @Test
    fun `more than 200 actions are refused before any call`() {
        val e = assertThrows<IllegalArgumentException> { gateway.prepare(requestFor(ids(201))) }

        assertThat(e).isInstanceOf(InvalidAiRequestException::class.java)
        assertThat(e.message).contains("has more than 200 actions")
        assertThat(stub.requests).isEmpty()
    }

    @Test
    fun `the full NIS2-QNRCS v1 catalogue at its highest level fits the limits`() {
        val catalogue = registry.get("nis2-qnrcs", 1)!!
        val top = catalogue.levels.last().id
        val controls = catalogue.controls.map {
            ControlEvaluation(it.id, it.level, GAP, it.id.substringBefore('.'), GapReason.ANSWERED_NO)
        }
        val evaluation = Evaluation(
            engineVersion = "rules.v1",
            currentLevel = null,
            targetLevel = top,
            coverage = 0.0,
            controls = controls,
            framework = catalogue.framework,
            catalogueVersion = catalogue.version,
            domains = controls.map { it.domain }.distinct().map { DomainEvaluation(it, currentLevel = null, targetLevel = top) },
            gaps = controls.map { Gap(it.controlId, emptyList(), it.level, it.status, GapReason.ANSWERED_NO) },
        )

        val body = gateway.prepare(AiRequest(task = AiTask.ROADMAP, catalogue = catalogue, evaluation = evaluation))

        val n = catalogue.controls.size
        assertThat(n).isGreaterThan(MAX_ACTIONS)
        assertThat(gateway.fits(body)).isTrue()
        assertThat(batchesOf(body)).hasSize((n + ACTIONS_PER_BATCH - 1) / ACTIONS_PER_BATCH)
    }
}

/** draft() never writes to the Audit Trail. */
private object NoBatchAudit : AuditTrail {
    override fun record(action: String, entityType: String, entityId: String, details: Map<String, Any?>, provenance: AiProvenance?) =
        error("draft() must not write to the audit trail")
}
