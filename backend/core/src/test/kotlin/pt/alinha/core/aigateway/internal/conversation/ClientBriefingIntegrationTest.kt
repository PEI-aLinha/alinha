package pt.alinha.core.aigateway.internal.conversation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiOrganizationSource
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.audit.internal.AuditDatabase
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

private const val BASE = "/api/assistant/conversations"
private const val BRIEFING = "/api/assistant/briefing"

/** ADR 0024: the consultant's briefing endpoint and the suggested reply, through the real controllers and database. */
@SpringBootTest(classes = [AssistantWebTestApplication::class])
@AutoConfigureMockMvc
class ClientBriefingIntegrationTest {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            AuditDatabase.register(registry)
            registry.add("spring.jpa.open-in-view") { "false" }
            registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri") { "https://keycloak.test/realms/alinha" }
            registry.add("spring.security.oauth2.resourceserver.jwt.audiences") { "alinha-api" }
        }
    }

    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var ai: StubAiGateway
    @Autowired private lateinit var jdbc: JdbcTemplate

    private val tenant = TenantId(UUID.randomUUID())
    private val other = TenantId(UUID.randomUUID())
    private val rui = "rui-" + UUID.randomUUID()
    private val marta = "marta-" + UUID.randomUUID()

    @BeforeEach
    fun reset() {
        ai.asked.clear()
        ai.next = "Resposta [NIS2 art. 21]"
    }

    private fun json(body: String): JsonNode = JsonMapper().readTree(body)

    private fun bearer(role: String, sub: String, of: TenantId = tenant) = "Bearer $role.$sub.${of.value}"

    private fun create(sub: String = rui, role: String = "analyst", of: TenantId = tenant): String =
        json(
            mvc.post(BASE) {
                header("Authorization", bearer(role, sub, of))
                if (role == "consultant") header("X-Alinha-Tenant", of.value.toString())
                contentType = MediaType.APPLICATION_JSON
                content = "{}"
            }.andExpect { status { isCreated() } }.andReturn().response.contentAsString,
        ).get("id").asString()

    private fun post(path: String, body: String, sub: String, role: String, of: TenantId = tenant): ResultActionsDsl =
        mvc.post("$BASE/$path") {
            header("Authorization", bearer(role, sub, of))
            if (role == "consultant") header("X-Alinha-Tenant", of.value.toString())
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    private fun ask(id: String, text: String) =
        post("$id/messages", JsonMapper().writeValueAsString(mapOf("text" to text)), rui, "analyst").andExpect { status { isOk() } }

    private fun handoff(id: String, note: String? = null) =
        post("$id/handoff", note?.let { JsonMapper().writeValueAsString(mapOf("note" to it)) } ?: "{}", rui, "analyst").andExpect { status { isOk() } }

    private fun suggest(id: String, sub: String = marta, role: String = "consultant", of: TenantId = tenant) =
        post("$id/suggest-reply", "", sub, role, of)

    private fun briefing(role: String = "consultant", of: TenantId = tenant): ResultActionsDsl =
        mvc.get(BRIEFING) {
            header("Authorization", bearer(role, marta, of))
            if (role == "consultant") header("X-Alinha-Tenant", of.value.toString())
        }

    private fun messageCount(id: String) =
        jdbc.queryForObject("select count(*) from core.assistant_message where conversation_id = ?::uuid", Int::class.java, id)

    private fun auditActions(id: String): List<String?> = jdbc.queryForList(
        "select action from audit.audit_event where tenant_id = ? and entity_id = ? order by occurred_at, id", String::class.java, tenant.value, id,
    )

    // -- GET /api/assistant/briefing ------------------------------------------------------------------------------

    @Test
    fun `the briefing has exactly the contract's shape, with the plugins' sections, waiting conversations and changes`() {
        val waiting = create()
        ask(waiting, "Podemos usar a cloud?")
        handoff(waiting, "É urgente")

        val body = json(briefing().andExpect { status { isOk() } }.andReturn().response.contentAsString)

        assertThat(body.propertyNames().toList()).containsExactlyInAnyOrder("organizationName", "generatedAt", "sections", "nextActions")
        assertThat(body.get("organizationName").asString()).startsWith("Empresa ")
        assertThat(Instant.parse(body.get("generatedAt").asString())).isBefore(Instant.now().plusSeconds(5))
        assertThat(body.get("sections").toList().map { it.get("id").asString() }).containsExactly("risk-assets", "conversations", "changes")
        val risks = body.get("sections").get(0)
        assertThat(risks.propertyNames().toList()).containsExactlyInAnyOrder("id", "title", "status", "items")
        assertThat(risks.get("status").asString()).isEqualTo("attention")
        assertThat(risks.get("items").get(0).propertyNames().toList()).containsExactlyInAnyOrder("label", "value", "route")
        assertThat(risks.get("items").get(1).propertyNames().toList()).containsExactlyInAnyOrder("label", "value")
        val conversations = body.get("sections").get(1)
        assertThat(conversations.get("items").toList().map { it.get("label").asString() to it.get("value").asString() })
            .contains("À espera de um consultor" to "1 conversa", "Motivos" to "pedido pelo cliente: 1")
        val actions = body.get("nextActions")
        assertThat(actions.toList().map { it.get("label").asString() }).containsExactly("Rever as conversas à espera", "Rever os riscos altos")
        assertThat(actions.get(0).propertyNames().toList()).containsExactlyInAnyOrder("label", "reason")
        assertThat(actions.get(1).propertyNames().toList()).containsExactlyInAnyOrder("label", "route", "reason")
        // Never a message's text, nor a name, in what the consultant's dossier says about the conversations.
        assertThat(body.toString()).doesNotContain("Podemos usar a cloud", "É urgente", rui)
    }

    @Test
    fun `the changes section counts the audit trail by area, without actors`() {
        create()

        val changes = json(briefing().andReturn().response.contentAsString).get("sections").single { it.get("id").asString() == "changes" }

        assertThat(changes.get("items").toList().map { it.get("label").asString() }).contains("Conversas do assistente")
        assertThat(changes.toString()).doesNotContain(rui, marta)
    }

    @Test
    fun `only a consultant reads the briefing, and only of the organization in the header`() {
        briefing(role = "analyst").andExpect { status { isForbidden() } }
        briefing(role = "responsible").andExpect { status { isForbidden() } }
        mvc.get(BRIEFING).andExpect { status { isUnauthorized() } }

        // A waiting conversation of another organization is not in this one's briefing.
        val foreign = create(of = other)
        post("$foreign/messages", """{"text":"Pergunta sobre a política?"}""", rui, "analyst", other).andExpect { status { isOk() } }
        post("$foreign/handoff", "{}", rui, "analyst", other).andExpect { status { isOk() } }
        val conversations = json(briefing().andReturn().response.contentAsString).get("sections").single { it.get("id").asString() == "conversations" }
        assertThat(conversations.get("items").toList().map { it.get("value").asString() }).contains("nenhuma conversa")
    }

    // -- POST /api/assistant/conversations/{id}/suggest-reply -----------------------------------------------------

    @Test
    fun `suggests a draft reply to the client's last question, labelled, with its sources, storing and sending nothing`() {
        val id = create()
        ask(id, "O que é a NIS2?")
        ai.asked.clear()
        handoff(id, "Preciso de ajuda com os prazos de notificação")
        ai.next = AiDraft(
            "Tem de notificar o incidente em 24 horas [NIS2 art. 23] com os dados da [org:briefing].", "model-x", "question.v8",
            listOf("NIS2 art. 23"), Instant.now(), requiresHumanReview = false,
            organizationSources = listOf(AiOrganizationSource("org:briefing", "Ficha do cliente")),
        )
        val before = messageCount(id)

        val body = json(suggest(id).andExpect { status { isOk() } }.andReturn().response.contentAsString)

        assertThat(body.get("aiGenerated").asBoolean()).isTrue()
        assertThat(body.get("text").asString()).contains("24 horas")
        assertThat(body.get("sources").toList().map { it.asString() }).containsExactly("NIS2 art. 23")
        assertThat(body.get("organizationSources").toList().map { it.get("id").asString() to it.get("label").asString() })
            .containsExactly("org:briefing" to "Ficha do cliente")
        assertThat(messageCount(id)).isEqualTo(before)
        val request = ai.asked.single()
        assertThat(request.question).isEqualTo("Preciso de ajuda com os prazos de notificação")
        assertThat(request.includeOrganizationContext).isTrue()
        assertThat(request.includeAssistantActions).isFalse()
        assertThat(request.history.map { it.text }).containsExactly("O que é a NIS2?", "Resposta [NIS2 art. 21]")
        // Audited with the ids and provenance only, never the question or the draft.
        assertThat(auditActions(id)).contains("assistant.reply-suggested")
        val audited = jdbc.queryForList(
            "select details::text from audit.audit_event where entity_id = ? and action = 'assistant.reply-suggested'",
            String::class.java, id,
        ).single()
        assertThat(audited).doesNotContain("prazos de notificação", "24 horas")
    }

    @Test
    fun `a suggestion needs the review permission, a conversation the consultant may help with, and something asked`() {
        val id = create()
        ask(id, "O que é a NIS2?")

        suggest(id, rui, "analyst").andExpect { status { isForbidden() } }
        // Still the client's own: not shared with a consultant, so it does not exist for them.
        suggest(id).andExpect { status { isNotFound() } }
        suggest(UUID.randomUUID().toString()).andExpect { status { isNotFound() } }
        // A consultant is never offered another organization's conversation.
        handoff(id)
        suggest(id, of = other).andExpect { status { isNotFound() } }
        // The consultant's own conversation is not theirs to answer.
        suggest(create(marta, "consultant"), marta).andExpect { status { isForbidden() } }
        assertThat(ai.asked.size).isEqualTo(1)
    }

    @Test
    fun `a conversation where the client asked nothing has nothing to answer`() {
        val id = create()
        handoff(id)

        suggest(id).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("CONVERSATION_NOTHING_TO_ANSWER") }
        }
    }

    @Test
    fun `an unavailable AI Service is a 502 and an answer the checks refuse is a 422, with nothing audited`() {
        val id = create()
        ask(id, "O que é a NIS2?")
        handoff(id)

        ai.next = AiServiceUnavailableException(503, "down")
        suggest(id).andExpect { status { isBadGateway() }; jsonPath("$.code") { value("AI_UNAVAILABLE") } }
        ai.next = AiDraftRejectedException(AiDraftRejection.NO_SOURCES, "model-x", "question.v8")
        suggest(id).andExpect { status { isUnprocessableContent() }; jsonPath("$.code") { value("SUGGESTION_NOT_AVAILABLE") } }
        ai.next = AiDraft("Não sei", "model-x", "question.v8", emptyList(), Instant.now(), requiresHumanReview = false, notAnswered = true)
        suggest(id).andExpect { status { isUnprocessableContent() } }

        assertThat(auditActions(id)).doesNotContain("assistant.reply-suggested")
    }
}
