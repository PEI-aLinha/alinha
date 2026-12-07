package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationEventPublisher
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AiTurn
import pt.alinha.core.aigateway.AiTurnRole
import pt.alinha.core.audit.AiProvenance
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** A free-form legal question (FR21) through the gateway: the question is redacted data, not instructions. */
class DefaultAiGatewayQuestionTest {
    private val json = JsonMapper.builder().build()
    private val stub = StubAiService()
    private val tenants = object : TenantContext {
        override fun current(): TenantId = TenantId(UUID.randomUUID())
        override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
        override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
    }
    private val gateway = DefaultAiGateway(
        tenants,
        AiContextBuilder(tenants),
        QuestionContextBuilder(
            CatalogueRegistry("../../frameworks", ApplicationEventPublisher {}, TransactionOperations.withoutTransaction())
                .apply { onStartup() },
            noOrganizationContext(),
        ),
        Redactor(),
        AiContractValidator(json),
        stub,
        AiOutputChecks(AiContractValidator(json), KnownSources(setOf(StubAiService.SOURCE))),
        NoQuestionAudit,
        // ask() never touches the queue: a data source that is never connected is enough.
        AiRequestRepository(JdbcClient.create(DriverManagerDataSource())),
        AiServiceProperties(),
    )

    @Test
    fun `the question goes out redacted and its sources come back`() {
        val draft = gateway.ask(
            AiQuestionRequest(
                question = "Sou a Ana Silva (ana@exemplo.pt). Que medidas técnicas e organizativas tenho de tomar?",
                framework = "nis2-qnrcs",
                controlId = "GR.CO-3-B",
                personalData = setOf("Ana Silva"),
            ),
        )

        assertThat(draft.sources).containsExactly(StubAiService.SOURCE)
        val body = stub.requests.single()
        assertThat(body["task"]).isEqualTo("question")
        val sent = json.writeValueAsString(body)
        assertThat(sent).doesNotContain("Ana Silva").doesNotContain("ana@exemplo.pt").contains("medidas técnicas")
        val context = body["context"] as Map<*, *>
        assertThat(context.keys).containsExactly("untrusted", "page")
        assertThat((context["page"] as Map<*, *>)["controlId"]).isEqualTo("GR.CO-3-B")
    }

    @Test
    fun `a typed e-mail and NIF are redacted even though no caller knows them`() {
        // A name nobody declared the gateway cannot know; an e-mail and a NIF it finds by pattern (RNF13).
        gateway.ask(
            AiQuestionRequest(
                question = "Sou ana.silva@exemplo.pt, NIF 123456789. Que medidas técnicas tenho de tomar?",
                framework = "nis2-qnrcs",
                controlId = "GR.CO-3-B",
            ),
        )

        val sent = json.writeValueAsString(stub.requests.single())
        assertThat(sent)
            .doesNotContain("ana.silva@exemplo.pt")
            .doesNotContain("123456789")
            .contains("<email>")
            .contains("<nif>")
            .contains("medidas técnicas")
    }

    @Test
    fun `earlier turns are redacted like the question and sent under untrusted`() {
        gateway.ask(
            AiQuestionRequest(
                question = "E que medidas técnicas tenho de tomar?",
                history = listOf(
                    AiTurn(AiTurnRole.USER, "Sou ana.silva@exemplo.pt e a minha empresa tem 60 pessoas."),
                    AiTurn(AiTurnRole.ASSISTANT, "Com 60 pessoas é uma média empresa."),
                ),
            ),
        )

        val context = stub.requests.single()["context"] as Map<*, *>
        val sent = json.writeValueAsString(context)
        assertThat(sent).doesNotContain("ana.silva@exemplo.pt").contains("<email>").contains("média empresa")
        assertThat((context["untrusted"] as Map<*, *>).keys).containsExactly("question", "history")
    }
}

/** ask() never writes to the Audit Trail: the endpoint records the answer it returns. */
private object NoQuestionAudit : AuditTrail {
    override fun record(action: String, entityType: String, entityId: String, details: Map<String, Any?>, provenance: AiProvenance?) =
        error("ask() must not write to the audit trail")
}
