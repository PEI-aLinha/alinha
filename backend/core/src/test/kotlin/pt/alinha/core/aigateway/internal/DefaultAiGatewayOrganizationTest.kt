package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationEventPublisher
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AiOrganizationSource
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantContextProvider
import pt.alinha.core.aigateway.AssistantContextSection
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.audit.AiProvenance
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** ADR 0017: the organization's data leaves the core redacted, as untrusted data, and its citations come back checked. */
class DefaultAiGatewayOrganizationTest {
    private val json = JsonMapper.builder().build()
    private val stub = StubAiService()
    private val tenants = object : TenantContext {
        override fun current(): TenantId = TenantId(UUID.randomUUID())
        override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
        override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
    }
    private val risks = object : AssistantContextProvider {
        override val id = "risks"
        override val label = "Riscos"
        override fun contextFor(caller: AssistantCaller) = AssistantContextSection(
            listOf(
                AssistantFact("Total de riscos", "4"),
                AssistantFact("Contacto", "Escrever a ana.silva@exemplo.pt, NIF 123456789"),
            ),
        )
    }
    private val gateway = DefaultAiGateway(
        tenants,
        AiContextBuilder(tenants),
        QuestionContextBuilder(
            CatalogueRegistry("../../frameworks", ApplicationEventPublisher {}, TransactionOperations.withoutTransaction())
                .apply { onStartup() },
            OrganizationContextCollector(listOf(risks), tenants, object : Permissions {
                override fun has(resource: String, action: String) = true
            }),
        ),
        Redactor(),
        AiContractValidator(json),
        stub,
        AiOutputChecks(AiContractValidator(json), KnownSources(setOf(StubAiService.SOURCE))),
        object : AuditTrail {
            override fun record(
                action: String, entityType: String, entityId: String, details: Map<String, Any?>, provenance: AiProvenance?,
            ) = error("not used")
        },
        AiRequestRepository(JdbcClient.create(DriverManagerDataSource())),
        AiServiceProperties(),
    )

    @Test
    fun `the organization's data goes out redacted, under untrusted, and its citation comes back with the core's label`() {
        stub.response = {
            StubAiService.validDraft() + mapOf(
                "text" to "Tem 4 riscos [org:risks] [${StubAiService.SOURCE}].",
                "organizationSources" to listOf(mapOf("kind" to "organization", "id" to "org:risks", "label" to "X")),
            )
        }

        val draft = gateway.ask(AiQuestionRequest("Quantos riscos tenho?", includeOrganizationContext = true))

        val sent = json.writeValueAsString(stub.requests.single())
        assertThat(sent).doesNotContain("ana.silva@exemplo.pt").doesNotContain("123456789").contains("Total de riscos")
        val untrusted = (stub.requests.single()["context"] as Map<*, *>)["untrusted"] as Map<*, *>
        assertThat((untrusted["organization"] as List<*>).map { (it as Map<*, *>)["id"] }).containsExactly("org:risks")
        assertThat(draft.organizationSources).containsExactly(AiOrganizationSource("org:risks", "Riscos"))
    }
}
