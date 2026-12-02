package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationEventPublisher
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.audit.AiProvenance
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** A free-form legal question (FR21) through the gateway: the question is redacted data, not instructions. */
class DefaultAiGatewayQuestionTest {
    private val json = JsonMapper.builder().build()
    private val stub = StubAiService()
    private val gateway = DefaultAiGateway(
        AiContextBuilder(FixedTenant(TenantId(UUID.randomUUID()))),
        QuestionContextBuilder(
            CatalogueRegistry("../../frameworks", ApplicationEventPublisher {}, TransactionOperations.withoutTransaction())
                .apply { onStartup() },
        ),
        Redactor(),
        AiContractValidator(json),
        stub,
        AiOutputChecks(AiContractValidator(json), KnownSources(setOf(StubAiService.SOURCE))),
        NoQuestionAudit,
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
        assertThat(context.keys).containsExactly("question", "page")
        assertThat((context["page"] as Map<*, *>)["controlId"]).isEqualTo("GR.CO-3-B")
    }
}

/** ask() never writes to the Audit Trail: the endpoint records the answer it returns. */
private object NoQuestionAudit : AuditTrail {
    override fun record(action: String, entityType: String, entityId: String, details: Map<String, Any?>, provenance: AiProvenance?) =
        error("ask() must not write to the audit trail")
}
