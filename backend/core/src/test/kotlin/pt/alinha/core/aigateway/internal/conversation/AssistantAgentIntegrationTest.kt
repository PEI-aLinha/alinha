package pt.alinha.core.aigateway.internal.conversation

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
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import pt.alinha.core.access.internal.AccessWebConfig
import pt.alinha.core.access.internal.RequiresPermissionInterceptor
import pt.alinha.core.access.internal.RolePermissionRegistry
import pt.alinha.core.access.internal.SecurityConfig
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.AssistantPermissionSpec
import pt.alinha.core.aigateway.AssistantTool
import pt.alinha.core.aigateway.AssistantToolResult
import pt.alinha.core.aigateway.AssistantToolSpec
import pt.alinha.core.aigateway.internal.AiContextBuilder
import pt.alinha.core.aigateway.internal.AiContractValidator
import pt.alinha.core.aigateway.internal.AiOutputChecks
import pt.alinha.core.aigateway.internal.AiRequestRepository
import pt.alinha.core.aigateway.internal.AiServiceProperties
import pt.alinha.core.aigateway.internal.AssistantActions
import pt.alinha.core.aigateway.internal.AssistantAgent
import pt.alinha.core.aigateway.internal.AssistantAgentProperties
import pt.alinha.core.aigateway.internal.AssistantToolRegistry
import pt.alinha.core.aigateway.internal.DefaultAiGateway
import pt.alinha.core.aigateway.internal.KnownSources
import pt.alinha.core.aigateway.internal.OrganizationContextCollector
import pt.alinha.core.aigateway.internal.QuestionContextBuilder
import pt.alinha.core.aigateway.internal.Redactor
import pt.alinha.core.aigateway.internal.StubAiService
import pt.alinha.core.audit.internal.AuditActor
import pt.alinha.core.audit.internal.AuditDatabase
import pt.alinha.core.audit.internal.JpaAuditTrail
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.core.registry.PluginRegistry
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.internal.CorrelationIdFilter
import pt.alinha.core.tenant.internal.HibernateTenantResolver
import pt.alinha.core.tenant.internal.JwtTenantContext
import pt.alinha.core.tenant.internal.ScopedCorrelationContext
import pt.alinha.core.tenant.internal.TenantResolutionInterceptor
import pt.alinha.core.tenant.internal.TenantWebConfig
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

private const val CONVERSATIONS = "/api/assistant/conversations"
private const val ANSWER = "Tem conversas guardadas [org:list-conversations]."

/** What one run of the test tool saw. */
data class ToolRun(val caller: TenantId, val context: TenantId, val readOnly: Boolean, val visible: Long)

/** A tool that reads a tenant-filtered table, as a plugin's tool reads its own. */
class ConversationCountTool(
    private val conversations: ConversationRepository,
    private val tenants: TenantContext,
    private val jdbc: JdbcTemplate,
) : AssistantTool {
    /** A write the tool tries before reading, against the rules. */
    @Volatile var write: String? = null

    /** Whose conversations are counted: the same person in two organizations. */
    @Volatile var owner = ""

    val runs = CopyOnWriteArrayList<ToolRun>()
    override val spec = AssistantToolSpec(
        "list_conversations", "Conversas", "Counts the organization's conversations.",
        AssistantPermissionSpec("conversation", "read"),
    )

    override fun call(caller: AssistantCaller, args: Map<String, Any?>): AssistantToolResult {
        write?.let { jdbc.update(it) }
        val visible = conversations.findByOwnerSubOrderByUpdatedAtDesc(owner).size.toLong()
        runs += ToolRun(caller.tenant, tenants.current(), TransactionSynchronizationManager.isCurrentTransactionReadOnly(), visible)
        return AssistantToolResult(listOf(AssistantFact("Conversas", visible.toString())))
    }
}

/** ADR 0023: the tool loop through the controller, with the real gateway and the AI Service stubbed. */
@SpringBootTest(classes = [AssistantAgentTestApplication::class])
@AutoConfigureMockMvc
class AssistantAgentIntegrationTest {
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
    @Autowired private lateinit var tool: ConversationCountTool
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val tenant = TenantId(UUID.randomUUID())
    private val other = TenantId(UUID.randomUUID())
    private val rui = "rui-" + UUID.randomUUID()

    @BeforeEach
    fun reset() {
        ai.turns.clear()
        ai.requests.clear()
        tool.runs.clear()
        tool.owner = rui
        tool.write = null
        ai.turn = { body ->
            if (body["steps"] == null || (body["steps"] as List<*>).isEmpty()) {
                StubAiService.toolStep("list_conversations" to emptyMap(), text = "Texto que ninguém vê.")
            } else {
                StubAiService.finalStep(ANSWER, "org:list-conversations")
            }
        }
    }

    private fun bearer(tenantId: TenantId = tenant) = "Bearer analyst.$rui.${tenantId.value}"

    private fun json(body: String): JsonNode = JsonMapper().readTree(body)

    private fun create(tenantId: TenantId = tenant): String = json(
        mvc.post(CONVERSATIONS) {
            header("Authorization", bearer(tenantId))
            contentType = MediaType.APPLICATION_JSON
            content = "{}"
        }.andExpect { status { isCreated() } }.andReturn().response.contentAsString,
    ).get("id").asString()

    private fun send(id: String, path: String = "messages") = mvc.post("$CONVERSATIONS/$id/$path") {
        header("Authorization", bearer())
        contentType = MediaType.APPLICATION_JSON
        content = """{"text":"Quantas conversas temos?"}"""
    }.andExpect { status { isOk() } }.andReturn().response.contentAsString

    @Test
    fun `the tool sees the caller's tenant only, and the cited section keeps its label when read back`() {
        // Arrange: another organization's conversation, which a tool without the tenant filter would count.
        create(other)
        val id = create()

        // Act
        val sent = json(send(id))

        // Assert
        assertThat(tool.runs).containsExactly(ToolRun(tenant, tenant, readOnly = true, visible = 1))
        val reply = sent.get("messages").get(1)
        assertThat(reply.get("text").asString()).isEqualTo(ANSWER)
        assertThat(reply.get("organizationSources").get(0).get("label").asString()).isEqualTo("Conversas")
        assertThat(sent.toString()).doesNotContain("Texto que ninguém vê")
        assertThat(ai.requests).isEmpty()

        val listed = json(
            mvc.get(CONVERSATIONS) { header("Authorization", bearer()) }.andReturn().response.contentAsString,
        ).get("conversations").get(0).get("messages").get(1)
        assertThat(listed.get("organizationSources").get(0).get("id").asString()).isEqualTo("org:list-conversations")
        assertThat(listed.get("organizationSources").get(0).get("label").asString()).isEqualTo("Conversas")

        val audited = json(answered(id))
        assertThat(audited.get("mode").asString()).isEqualTo("agent")
        assertThat(audited.get("steps").asInt()).isEqualTo(2)
        assertThat(audited.get("tools").values().map { it.asString() }).containsExactly("list_conversations:ok")
        assertThat(answered(id)).doesNotContain("Texto").doesNotContain("Quantas").doesNotContain("guardadas")
    }

    @Test
    fun `a tool that tries to write is stopped by the database`() {
        val id = create()
        tool.write = "update core.assistant_conversation set topic = 'escrito' where id = '$id'"

        send(id)

        assertThat(json(answered(id)).get("tools").values().map { it.asString() }).containsExactly("list_conversations:error")
        assertThat(
            jdbc.queryForObject("select count(*) from core.assistant_conversation where topic = 'escrito'", Long::class.java),
        ).isZero()
    }

    @Test
    fun `the stream says which data is being consulted`() {
        val body = send(create(), "messages/stream")

        assertThat(body).contains("""data: {"stage":"consulting","label":"A consultar: Conversas"}""")
        assertThat(body.indexOf("consulting")).isBetween(body.indexOf("drafting"), body.indexOf("verifying"))
        assertThat(body).contains("event: message")
    }

    @Test
    fun `a service without tools answers through the draft path, audited as a fallback`() {
        ai.turn = { throw pt.alinha.core.aigateway.AiServiceUnavailableException(422, "tools_not_supported") }
        ai.response = {
            StubAiService.validDraft() + mapOf("items" to emptyList<Any>(), "promptVersion" to "question.v8")
        }
        val id = create()

        send(id)

        assertThat(ai.requests).hasSize(1)
        assertThat(tool.runs).isEmpty()
        val audited = json(answered(id))
        assertThat(audited.get("mode").asString()).isEqualTo("text-fallback")
        assertThat(audited.get("steps").asInt()).isEqualTo(1)
    }

    private fun answered(id: String): String = jdbc.queryForObject(
        "select details::text from audit.audit_event where tenant_id = ? and entity_id = ? and action = 'assistant.message-answered'",
        String::class.java, tenant.value, id,
    )!!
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
    Conversations::class, AssistantController::class, AssistantProblems::class, OrganizationSourceLabels::class,
    DefaultAiGateway::class, AiContextBuilder::class, QuestionContextBuilder::class, OrganizationContextCollector::class,
    Redactor::class, AiContractValidator::class, AiOutputChecks::class, AssistantActions::class,
    AssistantAgent::class, AssistantToolRegistry::class,
)
class AssistantAgentTestApplication {
    /** `role.sub.tenant`. */
    @Bean
    @Primary
    fun testJwtDecoder(): JwtDecoder = JwtDecoder { token ->
        val (role, sub, tenant) = token.split(".")
        Jwt.withTokenValue(token).header("alg", "none").subject(sub).claim("email_verified", true)
            .claim("realm_access", mapOf("roles" to listOf(role))).claim("tenant_id", tenant).build()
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
    fun conversationCountTool(conversations: ConversationRepository, tenants: TenantContext, jdbc: JdbcTemplate) =
        ConversationCountTool(conversations, tenants, jdbc)

    @Bean
    fun consultantContacts(): ConsultantContacts = object : ConsultantContacts {
        override fun consultantEmails() = emptyMap<String, String>()
    }
}
