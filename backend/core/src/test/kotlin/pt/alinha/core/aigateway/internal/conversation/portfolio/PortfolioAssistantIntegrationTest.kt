package pt.alinha.core.aigateway.internal.conversation.portfolio

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.data.jpa.repository.config.EnableJpaRepositories
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.access.internal.AccessWebConfig
import pt.alinha.core.access.internal.RequiresPermissionInterceptor
import pt.alinha.core.access.internal.RolePermissionRegistry
import pt.alinha.core.access.internal.SecurityConfig
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantContextProvider
import pt.alinha.core.aigateway.AssistantContextSection
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.internal.AiContextBuilder
import pt.alinha.core.aigateway.internal.AiContractValidator
import pt.alinha.core.aigateway.internal.AiOutputChecks
import pt.alinha.core.aigateway.internal.AiRequestRepository
import pt.alinha.core.aigateway.internal.AiServiceProperties
import pt.alinha.core.aigateway.internal.AssistantActions
import pt.alinha.core.aigateway.internal.AssistantAgentProperties
import pt.alinha.core.aigateway.internal.DefaultAiGateway
import pt.alinha.core.aigateway.internal.KnownSources
import pt.alinha.core.aigateway.internal.OrganizationContextCollector
import pt.alinha.core.aigateway.internal.QuestionContextBuilder
import pt.alinha.core.aigateway.internal.Redactor
import pt.alinha.core.aigateway.internal.StubAiService
import pt.alinha.core.aigateway.internal.conversation.AssistantProblems
import pt.alinha.core.aigateway.internal.conversation.ConversationRepository
import pt.alinha.core.aigateway.internal.conversation.OrganizationNames
import pt.alinha.core.audit.internal.AuditActor
import pt.alinha.core.audit.internal.AuditDatabase
import pt.alinha.core.audit.internal.JpaAuditTrail
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.core.registry.PluginRegistry
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.internal.AssignedTenantReader
import pt.alinha.core.tenant.internal.CorrelationIdFilter
import pt.alinha.core.tenant.internal.HibernateTenantResolver
import pt.alinha.core.tenant.internal.JwtTenantContext
import pt.alinha.core.tenant.internal.ScopedCorrelationContext
import pt.alinha.core.tenant.internal.TenantResolutionInterceptor
import pt.alinha.core.tenant.internal.TenantWebConfig
import pt.alinha.pluginapi.AlinhaPlugin
import pt.alinha.pluginapi.PluginKind
import pt.alinha.pluginapi.PluginManifest
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

private const val PORTFOLIO = "/api/assistant/portfolio/conversations"

/**
 * ADR 0028: the portfolio assistant through the controller, with the real gateway and the AI Service stubbed. A
 * consultant of two clients asks across them; a model that names a stranger's organization gets `invalid`.
 */
@SpringBootTest(classes = [PortfolioAssistantTestApplication::class])
@AutoConfigureMockMvc
class PortfolioAssistantIntegrationTest {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            AuditDatabase.register(registry)
            registry.add("spring.jpa.open-in-view") { "false" }
            registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri") { "https://keycloak.test/realms/alinha" }
            registry.add("spring.security.oauth2.resourceserver.jwt.audiences") { "alinha-api" }
            registry.add("alinha.assistant.agent.enabled") { "true" }
        }
    }

    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var ai: StubAiService
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val acme = TenantId(UUID.randomUUID())
    private val beta = TenantId(UUID.randomUUID())
    private val stranger = TenantId(UUID.randomUUID())
    private val marta = "marta-" + UUID.randomUUID()
    private val outra = "outra-" + UUID.randomUUID()

    @BeforeEach
    fun reset() {
        ai.turns.clear()
        PortfolioAssistantTestApplication.names[acme] = "Acme, Lda."
        PortfolioAssistantTestApplication.names[beta] = "Beta, S.A."
    }

    private fun bearer(role: String, sub: String, tenants: List<TenantId>) = "Bearer $role.$sub.${tenants.joinToString("+") { it.value.toString() }}"
    private fun consultant(sub: String = marta) = bearer("consultant", sub, listOf(acme, beta))
    private fun json(body: String): JsonNode = JsonMapper().readTree(body)

    private fun create(auth: String = consultant()): String = json(
        mvc.post(PORTFOLIO) { header("Authorization", auth) }.andExpect { status { isCreated() } }.andReturn().response.contentAsString,
    ).get("id").asString()

    private fun ask(id: String, text: String = "Como estão os clientes?", auth: String = consultant()) = mvc.post("$PORTFOLIO/$id/messages") {
        header("Authorization", auth)
        contentType = MediaType.APPLICATION_JSON
        content = JsonMapper().writeValueAsString(mapOf("text" to text))
    }

    @Test
    fun `a consultant asks across two clients with no tenant header, each section naming its client`() {
        val id = create()
        ai.turn = { body ->
            val steps = body["steps"] as List<*>
            when (steps.size) {
                0 -> StubAiService.toolStep("clients_summary" to emptyMap())
                1 -> StubAiService.toolStep(
                    "client_overview" to mapOf("organization_id" to acme.value.toString()),
                    "client_overview" to mapOf("organization_id" to beta.value.toString()),
                    step = 2,
                )
                else -> StubAiService.finalStep("A Acme e a Beta [org:clients-summary] [org:client-overview] [org:client-overview-2].", "org:clients-summary", "org:client-overview", "org:client-overview-2")
            }
        }

        val sent = json(ask(id).andExpect { status { isOk() } }.andReturn().response.contentAsString)

        assertThat(sent.get("messages").get(1).get("text").asString()).contains("Acme e a Beta")
        val results = ai.turns.last().let { it["steps"] as List<*> }.flatMap { (it as Map<*, *>)["results"] as List<*> }.map { it as Map<*, *> }
        val overviews = results.filter { (it["sectionId"] as String).startsWith("org:client-overview") }
        assertThat(overviews).hasSize(2)
        assertThat(overviews.map { it["label"] as String }).containsExactly("Dados de um cliente: Acme, Lda.", "Dados de um cliente: Beta, S.A.")
        val facts = overviews.map { it["facts"].toString() }
        assertThat(facts[0]).contains("Fuga de dados").doesNotContain("Ransomware")
        assertThat(facts[1]).contains("Ransomware").doesNotContain("Fuga de dados")
    }

    @Test
    fun `a model naming an organization outside the token gets invalid, with nothing read`() {
        val id = create()
        ai.turn = { body ->
            if ((body["steps"] as List<*>).isEmpty()) {
                StubAiService.toolStep("client_overview" to mapOf("organization_id" to stranger.value.toString()))
            } else {
                StubAiService.finalStep("Não consegui.", kind = "guidance")
            }
        }

        ask(id).andExpect { status { isOk() } }

        val result = (ai.turns.last()["steps"] as List<*>).flatMap { (it as Map<*, *>)["results"] as List<*> }.single() as Map<*, *>
        assertThat(result["status"]).isEqualTo("invalid")
        assertThat(result["facts"] as List<*>).isEmpty()
        assertThat(result.toString()).doesNotContain(stranger.value.toString())
    }

    @Test
    fun `only a consultant with portfolio read gets in, and a person only sees their own conversations`() {
        val id = create()

        mvc.get(PORTFOLIO) { header("Authorization", bearer("analyst", marta, listOf(acme))) }.andExpect { status { isForbidden() } }
        mvc.get("$PORTFOLIO/$id") { header("Authorization", consultant(outra)) }.andExpect { status { isNotFound() } }
        mvc.delete("$PORTFOLIO/$id") { header("Authorization", consultant(outra)) }.andExpect { status { isNotFound() } }
        mvc.get("$PORTFOLIO/$id") { header("Authorization", consultant()) }.andExpect { status { isOk() } }
        assertThat(json(mvc.get(PORTFOLIO) { header("Authorization", consultant(outra)) }.andReturn().response.contentAsString).get("conversations")).isEmpty()
    }

    @Test
    fun `every write is audited without text, and an unavailable AI stores nothing`() {
        val id = create()
        ai.turn = { StubAiService.finalStep("Tudo bem.", kind = "guidance") }
        ask(id, "Pergunta secreta sobre clientes").andExpect { status { isOk() } }
        ai.turn = { throw pt.alinha.core.aigateway.AiServiceUnavailableException(503, "down") }
        ask(id, "Outra pergunta").andExpect { status { isServiceUnavailable() } }
        mvc.delete("$PORTFOLIO/$id") { header("Authorization", consultant()) }.andExpect { status { isNoContent() } }

        val audit = jdbc.queryForList("select action, details::text as d from core.portfolio_audit_event where entity_id = ? order by occurred_at", id)
        assertThat(audit.map { it["action"] }).containsExactly(
            "portfolio-assistant.conversation-created", "portfolio-assistant.message-sent", "portfolio-assistant.conversation-deleted",
        )
        assertThat(audit.joinToString { it["d"].toString() }).doesNotContain("secreta").doesNotContain("Tudo bem")
        assertThat(jdbc.queryForObject("select count(*) from core.portfolio_message where conversation_id = ?::uuid", Long::class.java, id)).isZero()
    }

    @Test
    fun `the audit trail of the portfolio is insert only`() {
        val id = create()

        val failure = runCatching { jdbc.update("update core.portfolio_audit_event set actor = 'x' where entity_id = ?", id) }
        assertThat(failure.exceptionOrNull()).hasMessageContaining("insert-only")
    }

    @Test
    fun `a question with no letters is refused before anything is asked`() {
        val id = create()

        ask(id, "1234").andExpect { status { isUnprocessableContent() } }
        assertThat(ai.turns).isEmpty()
    }
}

@SpringBootConfiguration
@EnableAutoConfiguration
@EnableConfigurationProperties(AssistantAgentProperties::class)
@EntityScan(basePackages = ["pt.alinha.core.aigateway.internal.conversation", "pt.alinha.core.audit"])
@EnableJpaRepositories(basePackageClasses = [ConversationRepository::class])
@Import(
    SecurityConfig::class, AccessWebConfig::class, RequiresPermissionInterceptor::class,
    RolePermissionRegistry::class, PluginRegistry::class,
    TenantWebConfig::class, TenantResolutionInterceptor::class, JwtTenantContext::class,
    HibernateTenantResolver::class, CorrelationIdFilter::class, ScopedCorrelationContext::class, AuditActor::class, JpaAuditTrail::class,
    AssignedTenantReader::class, OrganizationNames::class,
    PortfolioConversations::class, PortfolioAssistantController::class, PortfolioAssistantAgent::class, PortfolioTools::class, PortfolioAudit::class,
    AssistantProblems::class, DefaultAiGateway::class, AiContextBuilder::class, QuestionContextBuilder::class, OrganizationContextCollector::class,
    Redactor::class, AiContractValidator::class, AiOutputChecks::class, AssistantActions::class,
)
class PortfolioAssistantTestApplication {
    companion object {
        /** The name each tenant's `organization` provider reports. */
        val names = java.util.concurrent.ConcurrentHashMap<TenantId, String>()
    }

    /** `role.sub.tenant[+tenant]`: a consultant's list is the `tenants` claim. */
    @Bean
    @Primary
    fun testJwtDecoder(): JwtDecoder = JwtDecoder { token ->
        val (role, sub, tenants) = token.split(".")
        val ids = tenants.split("+")
        Jwt.withTokenValue(token).header("alg", "none").subject(sub).claim("email_verified", true)
            .claim("realm_access", mapOf("roles" to listOf(role)))
            .apply { if (role == "consultant") claim("tenants", ids) else claim("tenant_id", ids.first()) }
            .build()
    }

    /** `portfolio:read` is declared by the dashboard-reports plugin, which is not in the core's tests. */
    @Bean
    fun portfolioPlugin(): AlinhaPlugin = object : AlinhaPlugin {
        override val manifest = PluginManifest(
            id = "fixture", name = "Fixture", kind = PluginKind.FEATURE, version = "1.0.0",
            permissions = setOf("portfolio:read"), rolePermissions = mapOf("consultant" to setOf("portfolio:read")),
        )
    }

    @Bean
    fun organizationProvider() = object : AssistantContextProvider {
        override val id = "organization"
        override val label = "Organização"
        override fun contextFor(caller: AssistantCaller) =
            AssistantContextSection(listOf(AssistantFact("Nome", names[caller.tenant] ?: "Organização")))
    }

    @Bean
    fun risksProvider() = object : AssistantContextProvider {
        override val id = "risks"
        override val label = "Riscos"
        override fun contextFor(caller: AssistantCaller) = AssistantContextSection(
            listOf(AssistantFact("Risco mais alto", if (names[caller.tenant]?.startsWith("Acme") == true) "Fuga de dados" else "Ransomware")),
        )
    }

    @Bean
    fun stubAiService() = StubAiService()

    @Bean
    fun knownSources() = KnownSources(setOf(StubAiService.SOURCE))

    @Bean
    fun aiServiceProperties() = AiServiceProperties()

    @Bean
    fun aiRequestRepository(jdbc: JdbcClient) = AiRequestRepository(jdbc)

    @Bean
    fun catalogueRegistry(events: ApplicationEventPublisher, transactions: TransactionOperations) =
        CatalogueRegistry("../../frameworks", events, transactions)

    @Bean
    fun consultantContacts(): ConsultantContacts = object : ConsultantContacts {
        override fun consultantEmails() = emptyMap<String, String>()
    }
}
