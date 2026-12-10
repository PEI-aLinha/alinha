package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.context.ApplicationEventPublisher
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiPolicyRequest
import pt.alinha.core.aigateway.AiRequest
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.aigateway.PolicyAnswer
import pt.alinha.core.aigateway.PolicyQuestion
import pt.alinha.core.aigateway.PolicyType
import pt.alinha.core.aigateway.UnknownSourceException
import pt.alinha.core.audit.AiProvenance
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.core.compliance.Catalogue
import pt.alinha.core.compliance.Control
import pt.alinha.core.compliance.ControlStatus
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** RF23: a guided policy draft through the gateway, and the excerpts the assistant's sources link to. */
class DefaultAiGatewayPolicyTest {
    private val json = JsonMapper.builder().build()
    private val stub = StubAiService()
    private val tenant = TenantId(UUID.randomUUID())
    private val tenants = object : TenantContext {
        override fun current(): TenantId = tenant
        override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
        override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
    }
    private val known = KnownSources(setOf(StubAiService.SOURCE))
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
        AiOutputChecks(AiContractValidator(json), known),
        NoPolicyAudit,
        AiRequestRepository(JdbcClient.create(DriverManagerDataSource())),
        AiServiceProperties(),
        knownSources = known,
    )

    private val policy = PolicyType(
        "backup", "Política de cópias de segurança", "Como se copiam os dados.", listOf("NIS2", "RGPD"),
        listOf(PolicyQuestion("data", "Que dados têm de ser copiados?"), PolicyQuestion("owner", "Quem é o responsável?")),
    )

    @Test
    fun `the catalogue entry is trusted context and the answers travel as redacted untrusted data`() {
        val draft = gateway.draftPolicy(
            AiPolicyRequest(
                policy,
                listOf(PolicyAnswer("data", "Ficheiros dos clientes. Contacto ana@exemplo.pt, NIF 123456789."), PolicyAnswer("owner", "Rui Costa")),
                personalData = setOf("Rui Costa"),
            ),
        )

        assertThat(draft.sources).containsExactly(StubAiService.SOURCE)
        val body = stub.requests.single()
        assertThat(body["task"]).isEqualTo("policy")
        val context = body["context"] as Map<*, *>
        assertThat(context.keys).containsExactly("policy", "untrusted")
        assertThat((context["policy"] as Map<*, *>)["id"]).isEqualTo("backup")
        assertThat(((context["policy"] as Map<*, *>)["questions"] as List<*>)).hasSize(2)
        val answers = (((context["untrusted"] as Map<*, *>)["policy"]) as Map<*, *>)["answers"] as List<*>
        assertThat(answers).hasSize(2)
        val sent = json.writeValueAsString(body)
        assertThat(sent).doesNotContain("ana@exemplo.pt").doesNotContain("123456789").doesNotContain("Rui Costa")
        assertThat(sent).contains("Ficheiros dos clientes")
    }

    @Test
    fun `a policy draft that cites nothing is refused`() {
        stub.response = { StubAiService.validDraft(sources = emptyList()) }

        val refused = assertThrows<AiDraftRejectedException> {
            gateway.draftPolicy(AiPolicyRequest(policy, listOf(PolicyAnswer("data", "Tudo"))))
        }

        assertThat(refused.reason).isEqualTo(AiDraftRejection.NO_SOURCES)
    }

    @Test
    fun `a policy draft that cites a made-up reference is refused`() {
        stub.response = { StubAiService.validDraft().plus("text" to "Texto [Lei n.º 99/2099, art. 1.º] [${StubAiService.SOURCE}].") }

        val refused = assertThrows<AiDraftRejectedException> {
            gateway.draftPolicy(AiPolicyRequest(policy, listOf(PolicyAnswer("data", "Tudo"))))
        }

        assertThat(refused.reason).isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
    }

    @Test
    fun `a placeholder for what the answers do not say is not mistaken for a citation`() {
        stub.response = {
            StubAiService.validDraft().plus("text" to "Responsável: [Nome do responsável]. Base legal [${StubAiService.SOURCE}].")
        }

        val draft = gateway.draftPolicy(AiPolicyRequest(policy, listOf(PolicyAnswer("data", "Tudo"))))

        assertThat(draft.text).contains("[Nome do responsável]")
    }

    @Test
    fun `an AI Service outage reaches the caller`() {
        stub.response = { throw AiServiceUnavailableException(503, null) }

        assertThrows<AiServiceUnavailableException> {
            gateway.draftPolicy(AiPolicyRequest(policy, listOf(PolicyAnswer("data", "Tudo"))))
        }
    }

    @Test
    fun `the roadmap flow never takes a policy task`() {
        val refused = assertThrows<IllegalArgumentException> {
            gateway.prepare(AiRequest(AiTask.POLICY, catalogueOf(), evaluationOf(mapOf("C-1" to ControlStatus.GAP))))
        }
        assertThat(refused.message).contains("draftPolicy")
    }

    @Test
    fun `an excerpt is looked up only for a reference the knowledge base lists`() {
        val excerpt = gateway.excerpt("  ${StubAiService.SOURCE.uppercase()} ".trim())

        assertThat(excerpt.text).isEqualTo("Texto do artigo.")
        assertThat(stub.excerptRequests).hasSize(1)
    }

    @Test
    fun `an unknown, blank or oversized reference is refused without calling the AI Service`() {
        listOf("Lei inventada 1/2000", " ", "x".repeat(201)).forEach {
            assertThrows<UnknownSourceException> { gateway.excerpt(it) }
        }
        assertThat(stub.excerptRequests).isEmpty()
    }

    @Test
    fun `a reference the AI Service does not know is unknown too`() {
        stub.excerpts = { null }

        assertThrows<UnknownSourceException> { gateway.excerpt(StubAiService.SOURCE) }
    }

    @Test
    fun `an excerpt is cut at the response limit and an outage reaches the caller`() {
        stub.excerpts = { "a".repeat(DefaultAiGateway.MAX_EXCERPT_CHARS + 10) }
        assertThat(gateway.excerpt(StubAiService.SOURCE).text).hasSize(DefaultAiGateway.MAX_EXCERPT_CHARS)

        stub.excerpts = { throw AiServiceUnavailableException(502, null) }
        assertThrows<AiServiceUnavailableException> { gateway.excerpt(StubAiService.SOURCE) }
    }

    private fun catalogueOf() = Catalogue(
        framework = "nis2-qnrcs", version = 1, title = "NIS2", sources = emptyList(), requirements = emptyList(),
        controls = listOf(Control("C-1", "Requisitos", "basic", false, emptyList(), emptyList())),
    )
}

private object NoPolicyAudit : AuditTrail {
    override fun record(action: String, entityType: String, entityId: String, details: Map<String, Any?>, provenance: AiProvenance?) =
        error("the gateway must not write to the audit trail here")
}
