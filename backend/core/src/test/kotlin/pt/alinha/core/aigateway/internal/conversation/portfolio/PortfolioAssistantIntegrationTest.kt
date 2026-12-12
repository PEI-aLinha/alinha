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
import pt.alinha.core.aigateway.internal.AssistantToolRegistry
import pt.alinha.core.aigateway.AssistantPermissionSpec
import pt.alinha.core.aigateway.AssistantTool
import pt.alinha.core.aigateway.AssistantToolResult
import pt.alinha.core.aigateway.AssistantToolSpec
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
import pt.alinha.core.audit.internal.AuditAnonymiser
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
            registry.add("alinha.audit.anonymisation.pepper") { "0123456789abcdef-test-pepper" }
        }
    }

    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var ai: StubAiService
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var retention: PortfolioRetention
    @Autowired private lateinit var anonymiser: AuditAnonymiser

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
        val audience = (ai.turns.last()["context"] as Map<*, *>)["assistant"] as Map<*, *>
        assertThat(audience["role"]).isEqualTo("consultant")
        assertThat(audience["area"]).isEqualTo("portfolio")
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
        assertThat(failure.exceptionOrNull()?.cause).hasMessageContaining("insert-only")
        val delete = runCatching { jdbc.update("delete from core.portfolio_audit_event where entity_id = ?", id) }
        assertThat(delete.exceptionOrNull()?.cause).hasMessageContaining("insert-only")
    }

    @Test
    fun `the actor of a portfolio audit entry older than a year is pseudonymised, nothing else, and the entry stays`() {
        val oldId = UUID.randomUUID()
        val recentId = UUID.randomUUID()
        jdbc.update(
            "insert into core.portfolio_audit_event (id, actor, action, entity_id, details, occurred_at) values (?, ?, 'x', 'e', '{\"k\":1}'::jsonb, now() - interval '400 days')",
            oldId, marta,
        )
        jdbc.update("insert into core.portfolio_audit_event (id, actor, action, entity_id, occurred_at) values (?, ?, 'x', 'e', now())", recentId, marta)

        val changed = anonymiser.anonymisePortfolioOnce()

        assertThat(changed).isGreaterThanOrEqualTo(1)
        val old = jdbc.queryForMap("select actor, details::text as d, action from core.portfolio_audit_event where id = ?", oldId)
        assertThat(old["actor"].toString()).matches("anon-[0-9a-f]{32}").doesNotContain(marta)
        assertThat(old["d"]).isEqualTo("{\"k\": 1}")
        assertThat(jdbc.queryForObject("select actor from core.portfolio_audit_event where id = ?", String::class.java, recentId)).isEqualTo(marta)
        assertThat(anonymiser.anonymisePortfolioOnce()).isZero()
    }

    @Test
    fun `an application cannot change any other column of a portfolio audit entry, nor pseudonymise a recent one`() {
        val fresh = UUID.randomUUID()
        jdbc.update("insert into core.portfolio_audit_event (id, actor, action, entity_id, occurred_at) values (?, ?, 'x', 'e', now())", fresh, marta)

        val tooRecent = runCatching { jdbc.queryForObject("select core.anonymise_portfolio_actors(now(), 'a-pepper-of-16-chars', 10)", Int::class.java) }
        assertThat(tooRecent.exceptionOrNull()?.cause).hasMessageContaining("older than one year")
        assertThat(jdbc.queryForObject("select actor from core.portfolio_audit_event where id = ?", String::class.java, fresh)).isEqualTo(marta)
    }

    @Test
    fun `a stored answer keeps the client's name in its source labels`() {
        val id = create()
        ai.turn = { body ->
            when ((body["steps"] as List<*>).size) {
                0 -> StubAiService.toolStep("client_list_assets" to mapOf("organization_id" to beta.value.toString()))
                else -> StubAiService.finalStep("A Beta tem servidores [org:client-list-assets].", "org:client-list-assets")
            }
        }

        ask(id).andExpect { status { isOk() } }

        val stored = json(mvc.get("$PORTFOLIO/$id") { header("Authorization", consultant()) }.andReturn().response.contentAsString)
        val source = stored.get("messages").get(1).get("sources").get(0)
        assertThat(source.get("id").asString()).isEqualTo("org:client-list-assets")
        assertThat(source.get("label").asString()).isEqualTo("Ativos: Beta, S.A.")
    }

    @Test
    fun `a per client tool of a plugin answers for one client only`() {
        val id = create()
        ai.turn = { body ->
            when ((body["steps"] as List<*>).size) {
                0 -> StubAiService.toolStep(
                    "client_list_assets" to mapOf("organization_id" to acme.value.toString()),
                    "client_list_assets" to mapOf("organization_id" to stranger.value.toString()),
                )
                else -> StubAiService.finalStep("Não consegui.", kind = "guidance")
            }
        }

        ask(id).andExpect { status { isOk() } }

        val results = (ai.turns.last()["steps"] as List<*>).flatMap { (it as Map<*, *>)["results"] as List<*> }.map { it as Map<*, *> }
        assertThat(results.map { it["status"] }).containsExactly("ok", "invalid")
        assertThat(results[0]["facts"].toString()).contains("Servidores de Acme, Lda.").doesNotContain("Beta")
    }

    @Test
    fun `the stream sends the tool's progress as status events, then the message`() {
        val id = create()
        ai.turn = { body ->
            when ((body["steps"] as List<*>).size) {
                0 -> StubAiService.toolStep("clients_summary" to emptyMap())
                else -> StubAiService.finalStep("Tudo bem [org:clients-summary].", "org:clients-summary")
            }
        }

        val body = mvc.post("$PORTFOLIO/$id/messages/stream") {
            header("Authorization", consultant())
            contentType = MediaType.APPLICATION_JSON
            accept = MediaType.TEXT_EVENT_STREAM
            content = JsonMapper().writeValueAsString(mapOf("text" to "Como estão os clientes?"))
        }.andExpect { status { isOk() } }.andReturn().response.contentAsString

        assertThat(body).contains("event: status").contains("\"stage\":\"consulting\"").contains("A ver os seus clientes")
        assertThat(body.indexOf("event: status")).isLessThan(body.indexOf("event: message"))
        assertThat(body).contains("Tudo bem").doesNotContain("event: error")
    }

    @Test
    fun `the stream reports a failure as an error event with the problem of the plain endpoint`() {
        val id = create()
        ai.turn = { throw pt.alinha.core.aigateway.AiServiceUnavailableException(503, "down") }

        val body = mvc.post("$PORTFOLIO/$id/messages/stream") {
            header("Authorization", consultant())
            contentType = MediaType.APPLICATION_JSON
            content = JsonMapper().writeValueAsString(mapOf("text" to "Como estão os clientes?"))
        }.andExpect { status { isOk() } }.andReturn().response.contentAsString

        assertThat(body).contains("event: error").contains("503").doesNotContain("event: message")
    }

    @Test
    fun `the stream refuses an invalid question with the plain problem, before any event`() {
        val id = create()

        mvc.post("$PORTFOLIO/$id/messages/stream") {
            header("Authorization", consultant())
            contentType = MediaType.APPLICATION_JSON
            content = JsonMapper().writeValueAsString(mapOf("text" to "1234"))
        }.andExpect { status { isUnprocessableContent() } }
    }

    @Test
    fun `retention deletes conversations idle for 180 days with their messages, and audits counts only`() {
        val old = create()
        val fresh = create()
        ai.turn = { StubAiService.finalStep("Resposta antiga.", kind = "guidance") }
        ask(old, "Pergunta antiga sobre clientes")
        val stale = java.sql.Timestamp.from(java.time.Instant.now().minus(java.time.Duration.ofDays(181)))
        jdbc.update("update core.portfolio_conversation set last_activity_at = ?, updated_at = ? where id = ?::uuid", stale, stale, old)

        val purged = retention.purge()

        assertThat(purged).isGreaterThanOrEqualTo(1)
        assertThat(jdbc.queryForObject("select count(*) from core.portfolio_conversation where id = ?::uuid", Long::class.java, old)).isZero()
        assertThat(jdbc.queryForObject("select count(*) from core.portfolio_message where conversation_id = ?::uuid", Long::class.java, old)).isZero()
        assertThat(jdbc.queryForObject("select count(*) from core.portfolio_conversation where id = ?::uuid", Long::class.java, fresh)).isEqualTo(1)
        val entry = jdbc.queryForMap(
            "select actor, entity_id, details::text as d from core.portfolio_audit_event where action = 'portfolio-assistant.conversations-expired' order by occurred_at desc limit 1",
        )
        assertThat(entry["actor"]).isEqualTo("system")
        assertThat(entry["d"].toString()).contains("\"conversations\"").contains("\"messages\"").doesNotContain("antiga").doesNotContain(marta)
    }

    private fun proposal(client: TenantId?, name: String = "SRV01") = mapOf(
        "organization_id" to client?.value?.toString(), "name" to name, "type" to "server", "owner" to "TI", "criticality" to "high",
    ).filterValues { it != null }

    private fun proposeThen(tool: String, args: Map<String, Any?>): List<Map<String, Any?>> {
        ai.turn = { body ->
            if ((body["steps"] as List<*>).isEmpty()) StubAiService.toolStep(tool to args)
            else StubAiService.finalStep("Proponho no cartão. Confirme.", kind = "guidance")
        }
        return emptyList()
    }

    private fun result(): Map<*, *> =
        (ai.turns.last()["steps"] as List<*>).flatMap { (it as Map<*, *>)["results"] as List<*> }.single() as Map<*, *>

    private fun cardsOf(view: JsonNode): JsonNode = view.get("messages").get(1).get("proposedActions")

    @Test
    fun `a proposal for a client of the portfolio becomes a card naming that client, and its outcome is audited once`() {
        val id = create()
        proposeThen("propose_create_asset", proposal(acme))

        val sent = json(ask(id, "Regista o SRV01 na Acme").andExpect { status { isOk() } }.andReturn().response.contentAsString)

        assertThat(result()["status"]).isEqualTo("ok")
        val card = cardsOf(sent).single()
        assertThat(card.get("actionId").asString()).isEqualTo("create-asset")
        assertThat(card.get("organizationId").asString()).isEqualTo(acme.value.toString())
        assertThat(card.get("organizationName").asString()).isEqualTo("Acme, Lda.")
        assertThat(card.get("state").asString()).isEqualTo("pending")
        assertThat(card.get("request").get("method").asString()).isEqualTo("POST")
        assertThat(ai.turns.last().toString()).contains("propose_create_asset")
        val offered = ((ai.turns.last()["context"] as Map<*, *>)["assistant"] as Map<*, *>)["actions"] as List<*>
        assertThat(offered.map { (it as Map<*, *>)["id"] }).contains("create-asset").doesNotContain("mark-notifications-read")

        val done = json(report(id, card.get("id").asString(), "executed").andExpect { status { isOk() } }.andReturn().response.contentAsString)

        assertThat(cardsOf(done).single().get("state").asString()).isEqualTo("executed")
        val audit = jdbc.queryForList("select details::text as d from core.portfolio_audit_event where action = 'portfolio-assistant.action-executed' and entity_id = ?", id)
        assertThat(audit).hasSize(1)
        assertThat(audit.single()["d"].toString()).contains(acme.value.toString()).contains("create-asset").doesNotContain("SRV01")
        report(id, card.get("id").asString(), "executed").andExpect { status { isConflict() } }
        report(id, card.get("id").asString(), "dismissed").andExpect { status { isConflict() } }
        assertThat(jdbc.queryForObject("select count(*) from core.portfolio_audit_event where action like 'portfolio-assistant.action-%' and entity_id = ?", Long::class.java, id)).isEqualTo(1)
    }

    @Test
    fun `a proposal for an organization outside the portfolio is invalid, with no card and nothing revealed`() {
        val id = create()
        proposeThen("propose_create_asset", proposal(stranger))

        val sent = json(ask(id).andExpect { status { isOk() } }.andReturn().response.contentAsString)

        assertThat(result()["status"]).isEqualTo("invalid")
        assertThat(result().toString()).doesNotContain(stranger.value.toString())
        assertThat(cardsOf(sent)).isEmpty()
    }

    @Test
    fun `a proposal with no client, or a client that is not an id, gets no card`() {
        for (organization in listOf(null, "Acme", "")) {
            val id = create()
            proposeThen("propose_create_asset", proposal(null) + if (organization == null) emptyMap() else mapOf("organization_id" to organization))

            val sent = json(ask(id).andExpect { status { isOk() } }.andReturn().response.contentAsString)

            assertThat(result()["status"]).isEqualTo("invalid")
            assertThat(cardsOf(sent)).isEmpty()
        }
    }

    @Test
    fun `an operation the consultant may not do is refused whatever the client`() {
        val id = create()
        proposeThen("propose_create_risk", mapOf("organization_id" to acme.value.toString(), "threat" to "Ransomware", "likelihood" to 3, "impact" to 4))

        val sent = json(ask(id).andExpect { status { isOk() } }.andReturn().response.contentAsString)

        assertThat(result()["status"]).isEqualTo("denied")
        assertThat(cardsOf(sent)).isEmpty()
    }

    @Test
    fun `two clients get two cards that never mix, and cancelling one leaves the other pending`() {
        val id = create()
        ai.turn = { body ->
            if ((body["steps"] as List<*>).isEmpty()) {
                StubAiService.toolStep("propose_create_asset" to proposal(acme, "SRV-A"), "propose_create_asset" to proposal(beta, "SRV-B"))
            } else {
                StubAiService.finalStep("Proponho um ativo em cada cliente.", kind = "guidance")
            }
        }

        val sent = json(ask(id).andExpect { status { isOk() } }.andReturn().response.contentAsString)

        val cards = cardsOf(sent).toList()
        assertThat(cards).hasSize(2)
        assertThat(cards.map { it.get("organizationId").asString() }).containsExactlyInAnyOrder(acme.value.toString(), beta.value.toString())
        val forAcme = cards.single { it.get("organizationId").asString() == acme.value.toString() }
        assertThat(forAcme.get("details").toString()).contains("SRV-A").doesNotContain("SRV-B")
        assertThat(forAcme.get("organizationName").asString()).isEqualTo("Acme, Lda.")

        val after = json(report(id, forAcme.get("id").asString(), "dismissed").andExpect { status { isOk() } }.andReturn().response.contentAsString)

        assertThat(cardsOf(after).toList().map { it.get("state").asString() }).containsExactlyInAnyOrder("dismissed", "pending")
    }

    @Test
    fun `the same proposal again for the same client replaces the pending card`() {
        val id = create()
        proposeThen("propose_create_asset", proposal(acme))
        ask(id, "Regista o SRV01 na Acme").andExpect { status { isOk() } }

        val second = json(ask(id, "Regista o SRV01 na Acme, por favor").andExpect { status { isOk() } }.andReturn().response.contentAsString)

        val states = second.get("messages").flatMap { it.get("proposedActions").toList() }.map { it.get("state").asString() }
        assertThat(states).containsExactly("superseded", "pending")
    }

    @Test
    fun `a card of another consultant's conversation cannot be settled, and an unknown card is a 404`() {
        val id = create()
        proposeThen("propose_create_asset", proposal(acme))
        val card = cardsOf(json(ask(id).andReturn().response.contentAsString)).single().get("id").asString()

        report(id, card, "executed", consultant(outra)).andExpect { status { isNotFound() } }
        report(id, UUID.randomUUID().toString(), "executed").andExpect { status { isNotFound() } }
        report(id, card, "pending").andExpect { status { isUnprocessableContent() } }
    }

    private fun report(id: String, card: String, outcome: String, auth: String = consultant()) = mvc.post("$PORTFOLIO/$id/actions/$card/result") {
        header("Authorization", auth)
        contentType = MediaType.APPLICATION_JSON
        content = JsonMapper().writeValueAsString(mapOf("outcome" to outcome))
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
    PortfolioConversations::class, PortfolioAssistantController::class, PortfolioRetention::class, AssistantToolRegistry::class, AuditAnonymiser::class, PortfolioAssistantAgent::class, PortfolioTools::class, PortfolioAudit::class,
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
            permissions = setOf("portfolio:read", "asset:create", "risk:edit"),
            // The consultant may register assets but not risks in this fixture: the permission a proposal is checked against.
            rolePermissions = mapOf("consultant" to setOf("portfolio:read", "asset:create"), "analyst" to setOf("risk:edit")),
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

    /** A read-only tool of some plugin: the portfolio offers it per client, as `client_list_assets`. */
    @Bean
    fun assetsTool() = object : AssistantTool {
        override val spec = AssistantToolSpec(
            "list_assets", "Ativos", "Lists the assets.", AssistantPermissionSpec("portfolio", "read"), progress = "A ver os ativos…",
        )
        override fun call(caller: AssistantCaller, args: Map<String, Any?>) =
            AssistantToolResult(listOf(AssistantFact("Ativos", "Servidores de ${names[caller.tenant]}")))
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
