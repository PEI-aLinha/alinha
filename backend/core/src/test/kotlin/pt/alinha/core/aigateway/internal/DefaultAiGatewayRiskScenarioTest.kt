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
import pt.alinha.core.aigateway.AiRiskScenarioRequest
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.audit.AiProvenance
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** A proposed scenario, impact range and mitigation for one risk, through the gateway: nothing cited, nothing stored. */
class DefaultAiGatewayRiskScenarioTest {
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
        NoScenarioAudit,
        AiRequestRepository(JdbcClient.create(DriverManagerDataSource())),
        AiServiceProperties(),
        knownSources = known,
    )

    private val request = AiRiskScenarioRequest(
        threat = "Ransomware no servidor de ficheiros",
        vulnerability = "Cópias no mesmo servidor",
        assetName = "Servidor de ficheiros",
        assetType = "server",
        assetCriticality = "high",
        likelihood = 3,
        impact = 4,
        sector = "industria",
        sizeClass = "small",
    )

    private fun scenarioDraft(
        scenario: Map<String, Any?>? = proposal(),
        sources: List<String> = emptyList(),
        text: String = "Cenário: perda de acesso aos ficheiros.",
    ): Map<String, Any?> = StubAiService.validDraft(sources = sources).minus("items").plus(
        mapOf("text" to text, "promptVersion" to "risk-scenario.v1") + (scenario?.let { mapOf("riskScenario" to it) } ?: emptyMap()),
    )

    private fun proposal(
        min: Int = 8000,
        max: Int = 40000,
        mitigation: String = "Guardar uma cópia fora do servidor.",
    ): Map<String, Any?> = mapOf(
        "scenario" to "O servidor fica cifrado e a empresa perde o acesso aos ficheiros durante dias.",
        "impactMinEur" to min,
        "impactMaxEur" to max,
        "mitigation" to mitigation,
        "mitigationCostEur" to 1800,
    )

    @Test
    fun `the risk travels as redacted untrusted data and the profile as codes`() {
        stub.response = { scenarioDraft() }

        val draft = gateway.draftRiskScenario(
            request.copy(description = "Contacto ana@exemplo.pt, NIF 123456789.", personalData = setOf("Rui Costa")),
        )

        val body = stub.requests.single()
        assertThat(body["task"]).isEqualTo("risk-scenario")
        val untrusted = (body["context"] as Map<*, *>)["untrusted"] as Map<*, *>
        assertThat((body["context"] as Map<*, *>).keys).containsExactly("untrusted")
        assertThat((untrusted["risk"] as Map<*, *>)["threat"]).isEqualTo("Ransomware no servidor de ficheiros")
        assertThat((untrusted["risk"] as Map<*, *>)["assetName"]).isEqualTo("Servidor de ficheiros")
        assertThat(untrusted["organizationProfile"]).isEqualTo(mapOf("sector" to "industria", "sizeClass" to "small"))
        val sent = json.writeValueAsString(body)
        assertThat(sent).doesNotContain("ana@exemplo.pt").doesNotContain("123456789")
        assertThat(draft.riskScenario!!.impactMinEur).isEqualTo(8000)
        assertThat(draft.riskScenario!!.mitigationCostEur).isEqualTo(1800)
        assertThat(draft.sources).isEmpty()
        assertThat(draft.aiGenerated).isTrue()
        assertThat(draft.requiresHumanReview).isTrue()
        assertThat(draft.promptVersion).isEqualTo("risk-scenario.v1")
    }

    @Test
    fun `fields the risk does not have are not sent and no profile means no profile section`() {
        stub.response = { scenarioDraft() }

        gateway.draftRiskScenario(AiRiskScenarioRequest(threat = "Perda de portátil"))

        val untrusted = (stub.requests.single()["context"] as Map<*, *>)["untrusted"] as Map<*, *>
        assertThat(untrusted["risk"]).isEqualTo(mapOf("threat" to "Perda de portátil"))
        assertThat(untrusted.containsKey("organizationProfile")).isFalse()
    }

    @Test
    fun `the draft can be given provenance because the gateway issued it`() {
        stub.response = { scenarioDraft() }

        val draft = gateway.draftRiskScenario(request)

        assertThat(draft.provenance().promptVersion).isEqualTo("risk-scenario.v1")
        assertThat(draft.provenance().sources).isEmpty()
    }

    @Test
    fun `an answer without the proposal, with a minimum above the maximum or with blank text is refused`() {
        listOf(
            scenarioDraft(scenario = null),
            scenarioDraft(scenario = proposal(min = 50000, max = 1000)),
            scenarioDraft(scenario = proposal(mitigation = "      ")),
        ).forEach { answer ->
            stub.response = { answer }

            val refused = assertThrows<AiDraftRejectedException> { gateway.draftRiskScenario(request) }

            assertThat(refused.reason).isEqualTo(AiDraftRejection.INVALID_FORMAT)
        }
    }

    @Test
    fun `an amount outside the register's range or a negative one breaks the contract and is refused`() {
        listOf(proposal(min = -1), proposal(max = 2_000_000_000)).forEach { bad ->
            stub.response = { scenarioDraft(scenario = bad) }

            val refused = assertThrows<AiDraftRejectedException> { gateway.draftRiskScenario(request) }

            assertThat(refused.reason).isEqualTo(AiDraftRejection.INVALID_FORMAT)
        }
    }

    @Test
    fun `a proposal that cites sources, or a legal reference, is refused`() {
        stub.response = { scenarioDraft(sources = listOf(StubAiService.SOURCE)) }
        assertThat(assertThrows<AiDraftRejectedException> { gateway.draftRiskScenario(request) }.reason)
            .isEqualTo(AiDraftRejection.INVALID_FORMAT)

        stub.response = { scenarioDraft(text = "Cenário. Ver [Lei n.º 99/2099, art. 1.º].") }
        assertThat(assertThrows<AiDraftRejectedException> { gateway.draftRiskScenario(request) }.reason)
            .isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
    }

    @Test
    fun `an answer that is not labelled as AI-generated is refused`() {
        stub.response = { scenarioDraft().plus("aiGenerated" to false) }

        val refused = assertThrows<AiDraftRejectedException> { gateway.draftRiskScenario(request) }

        assertThat(refused.reason).isEqualTo(AiDraftRejection.NOT_LABELLED)
    }

    @Test
    fun `a request over the contract's limits is refused without calling the AI Service`() {
        assertThrows<InvalidAiRequestException> { gateway.draftRiskScenario(request.copy(threat = "x".repeat(201))) }
        assertThrows<InvalidAiRequestException> { gateway.draftRiskScenario(request.copy(likelihood = 9)) }
        assertThat(stub.requests).isEmpty()
    }

    @Test
    fun `an AI Service outage reaches the caller`() {
        stub.response = { throw AiServiceUnavailableException(503, null) }

        assertThrows<AiServiceUnavailableException> { gateway.draftRiskScenario(request) }
    }

    @Test
    fun `the roadmap flow never takes a risk scenario task`() {
        val refused = assertThrows<IllegalArgumentException> {
            gateway.prepare(pt.alinha.core.aigateway.AiRequest(pt.alinha.core.aigateway.AiTask.RISK_SCENARIO, catalogueOf(), evaluationOf(mapOf("C-1" to pt.alinha.core.compliance.ControlStatus.GAP))))
        }
        assertThat(refused.message).contains("draftRiskScenario")
    }

    private fun catalogueOf() = pt.alinha.core.compliance.Catalogue(
        framework = "nis2-qnrcs", version = 1, title = "NIS2", sources = emptyList(), requirements = emptyList(),
        controls = listOf(pt.alinha.core.compliance.Control("C-1", "Requisitos", "basic", false, emptyList(), emptyList())),
    )
}

private object NoScenarioAudit : AuditTrail {
    override fun record(action: String, entityType: String, entityId: String, details: Map<String, Any?>, provenance: AiProvenance?) =
        error("the gateway must not write to the audit trail here")
}
