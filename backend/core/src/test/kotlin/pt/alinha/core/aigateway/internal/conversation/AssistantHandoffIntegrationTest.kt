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
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AnswerKind
import pt.alinha.core.aigateway.AssistantActionKind
import pt.alinha.core.aigateway.ConversationConsultantReplied
import pt.alinha.core.aigateway.ConversationHandedBack
import pt.alinha.core.aigateway.ConversationHandedOff
import pt.alinha.core.aigateway.ConversationSubmittedForReview
import pt.alinha.core.aigateway.HandoffReason
import pt.alinha.core.aigateway.HandoffSignal
import pt.alinha.core.aigateway.ProposedAction
import pt.alinha.core.aigateway.ProposedField
import pt.alinha.core.aigateway.ProposedRequest
import pt.alinha.core.audit.internal.AuditDatabase
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

private const val BASE = "/api/assistant/conversations"

/** ADR 0018 (handoff to a consultant) and ADR 0019 (proposed actions) through the real controller and database. */
@SpringBootTest(classes = [AssistantWebTestApplication::class])
@AutoConfigureMockMvc
@RecordApplicationEvents
class AssistantHandoffIntegrationTest {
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
    @Autowired private lateinit var events: ApplicationEvents
    @Autowired private lateinit var retention: ConversationRetention
    @Autowired private lateinit var tenants: pt.alinha.core.tenant.TenantContext

    private val tenant = TenantId(UUID.randomUUID())
    private val rui = "rui-" + UUID.randomUUID()
    private val marta = "marta-" + UUID.randomUUID()
    private val pedro = "pedro-" + UUID.randomUUID()

    @BeforeEach
    fun reset() {
        ai.asked.clear()
        ai.next = "Resposta [NIS2 art. 21]"
    }

    private fun json(body: String): JsonNode = JsonMapper().readTree(body)

    private fun bearer(role: String, sub: String) = "Bearer $role.$sub.${tenant.value}"

    private fun create(sub: String = rui, role: String = "analyst"): String =
        json(
            mvc.post(BASE) {
                header("Authorization", bearer(role, sub))
                if (role == "consultant") header("X-Alinha-Tenant", tenant.value.toString())
                contentType = MediaType.APPLICATION_JSON
                content = "{}"
            }.andExpect { status { isCreated() } }.andReturn().response.contentAsString,
        ).get("id").asString()

    private fun post(path: String, body: String, sub: String, role: String): ResultActionsDsl =
        mvc.post("$BASE/$path") {
            header("Authorization", bearer(role, sub))
            if (role == "consultant") header("X-Alinha-Tenant", tenant.value.toString())
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    private fun send(id: String, text: String, sub: String = rui, role: String = "analyst", page: String? = null) =
        post(
            "$id/messages",
            JsonMapper().writeValueAsString(buildMap { put("text", text); page?.let { put("page", mapOf("route" to it)) } }),
            sub, role,
        )

    private fun handoff(id: String, body: String = "{}", sub: String = rui, role: String = "analyst") = post("$id/handoff", body, sub, role)
    private fun reply(id: String, text: String, sub: String = marta, role: String = "consultant") =
        post("$id/reply", JsonMapper().writeValueAsString(mapOf("text" to text)), sub, role)
    private fun handback(id: String, sub: String = marta, role: String = "consultant") = post("$id/handback", "{}", sub, role)
    private fun review(id: String, sub: String = marta) = post("$id/review", "{}", sub, "consultant")

    private fun body(result: ResultActionsDsl): JsonNode = json(result.andReturn().response.contentAsString)

    private fun conversationAs(id: String, sub: String, role: String): JsonNode =
        json(
            mvc.get(BASE) {
                header("Authorization", bearer(role, sub))
                if (role == "consultant") header("X-Alinha-Tenant", tenant.value.toString())
            }.andReturn().response.contentAsString,
        ).get("conversations").single { it.get("id").asString() == id }

    private fun handedOffEvents(id: String) = events.stream(ConversationHandedOff::class.java).filter { it.conversationId.toString() == id }.toList()

    private fun actionsOf(id: String): List<String?> = jdbc.queryForList(
        "select action from audit.audit_event where tenant_id = ? and entity_id = ? order by occurred_at, id", String::class.java, tenant.value, id,
    )

    private fun draft(
        text: String = "Boa prática: reveja os acessos.",
        kind: AnswerKind? = AnswerKind.GUIDANCE,
        handoff: HandoffSignal? = null,
        actions: List<ProposedAction> = emptyList(),
        notAnswered: Boolean = false,
    ) = AiDraft(
        text, "model-x", "question.v5", emptyList(), Instant.now(), requiresHumanReview = false, notAnswered = notAnswered,
        answerKind = kind, handoff = handoff, proposedActions = actions,
    )

    private fun assetAction() = ProposedAction(
        UUID.randomUUID(), "create-asset", AssistantActionKind.WRITE, "Registar um ativo", "Registar o ativo «Servidor».",
        mapOf("name" to "Servidor", "type" to "server", "owner" to "Rui", "criticality" to "high"), emptyList(), null,
        ProposedRequest("POST", "/risk-assets/assets", mapOf("name" to "Servidor", "type" to "server", "owner" to "Rui", "criticality" to "high")),
    )

    @Test
    fun `asking for a person hands the conversation off at once, without the AI or an e-mail`() {
        val id = create()

        send(id, "Quero falar com um consultor", page = "risks").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("handed_off") }
            jsonPath("$.handoff.active") { value(true) }
            jsonPath("$.handoff.reason") { value("requested") }
            jsonPath("$.messages.length()") { value(2) }
            jsonPath("$.messages[1].role") { value("notice") }
            jsonPath("$.messages[1].text") { value(Conversations.REQUESTED_NOTICE) }
        }

        assertThat(ai.asked).isEmpty()
        assertThat(handedOffEvents(id)).hasSize(1)
        assertThat(actionsOf(id)).contains("assistant.message-sent", "assistant.conversation-handed-off")
        // The consultant sees what the person typed.
        assertThat(conversationAs(id, marta, "consultant").get("messages").first().get("text").asString())
            .isEqualTo("Quero falar com um consultor")
    }

    @Test
    fun `the person's messages while a consultant is in the thread are stored without any AI call`() {
        val id = create()
        handoff(id).andExpect { status { isOk() } }

        send(id, "Estou a ver o problema no servidor").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("handed_off") }
            jsonPath("$.messages[-1:].role") { value("user") }
        }

        assertThat(ai.asked).isEmpty()
        assertThat(handedOffEvents(id)).hasSize(1)
        val seen = conversationAs(id, marta, "consultant").get("messages")
        assertThat(seen.last().get("text").asString()).isEqualTo("Estou a ver o problema no servidor")
    }

    @Test
    fun `the one-click handoff is idempotent, keeps the note for the consultant and is the owner's alone`() {
        val id = create()

        handoff(id, """{"note":"É urgente"}""").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("handed_off") }
            jsonPath("$.messages[0].text") { value("É urgente") }
            jsonPath("$.messages[1].role") { value("notice") }
        }
        handoff(id, """{"note":"outra vez"}""").andExpect {
            status { isOk() }
            jsonPath("$.messages.length()") { value(2) }
        }

        assertThat(handedOffEvents(id)).hasSize(1)
        handoff(id, sub = pedro).andExpect { status { isNotFound() } }
        handoff(create(), """{"note":"${"x".repeat(301)}"}""").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.errors[0].field") { value("note") }
        }
        // The audit trail has the reason and flags, never the note.
        val details = jdbc.queryForList(
            "select details::text from audit.audit_event where tenant_id = ? and entity_id = ? and action = 'assistant.conversation-handed-off'",
            String::class.java, tenant.value, id,
        ).single()
        assertThat(details).contains("requested", "withNote").doesNotContain("urgente")
    }

    @Test
    fun `an out of scope non-answer or a low confidence legal answer hands the conversation off by itself`() {
        listOf(
            HandoffReason.OUT_OF_SCOPE to draft("Sem resposta.", null, HandoffSignal(true, HandoffReason.OUT_OF_SCOPE), notAnswered = true),
            HandoffReason.LOW_CONFIDENCE to draft("Resposta [NIS2 art. 21].", AnswerKind.LEGAL, HandoffSignal(true, HandoffReason.LOW_CONFIDENCE)),
        ).forEach { (reason, answer) ->
            val id = create()
            ai.next = answer

            send(id, "Quais são os meus maiores riscos?").andExpect {
                status { isOk() }
                jsonPath("$.status") { value("handed_off") }
                jsonPath("$.handoff.active") { value(true) }
                jsonPath("$.handoff.reason") { value(reason.wireName) }
                jsonPath("$.messages[-1:].role") { value("notice") }
                jsonPath("$.messages[-1:].text") { value(Conversations.AUTO_NOTICE) }
            }

            assertThat(handedOffEvents(id)).hasSize(1)
            val details = jdbc.queryForList(
                "select details::text from audit.audit_event where tenant_id = ? and entity_id = ? and action = 'assistant.conversation-handed-off'",
                String::class.java, tenant.value, id,
            ).single()
            assertThat(details).contains("\"auto\"", reason.wireName)
        }
    }

    @Test
    fun `a signal that does not fit the answer, or a pleasantry, never hands off`() {
        listOf(
            "Quais são os meus maiores riscos?" to draft("Resposta.", AnswerKind.GUIDANCE, HandoffSignal(true, HandoffReason.OUT_OF_SCOPE)),
            "Quais são os meus maiores riscos?" to draft("Resposta.", AnswerKind.GUIDANCE, HandoffSignal(true, HandoffReason.LOW_CONFIDENCE)),
            "ok" to draft("Resposta [NIS2 art. 21].", AnswerKind.LEGAL, HandoffSignal(true, HandoffReason.LOW_CONFIDENCE)),
            "obrigado" to draft("Sem resposta.", null, HandoffSignal(true, HandoffReason.OUT_OF_SCOPE), notAnswered = true),
            "Olá" to draft("Resposta [NIS2 art. 21].", AnswerKind.LEGAL, HandoffSignal(true, HandoffReason.LOW_CONFIDENCE)),
        ).forEach { (text, answer) ->
            val id = create()
            ai.next = answer

            send(id, text).andExpect {
                status { isOk() }
                jsonPath("$.status") { value("open") }
                jsonPath("$.handoff") { value(null) }
            }

            assertThat(handedOffEvents(id)).isEmpty()
        }
    }

    @Test
    fun `an automatic handoff while a consultant is already in the thread adds no second notice or event`() {
        val id = create()
        handoff(id).andExpect { status { isOk() } }
        ai.next = draft("Sem resposta.", null, HandoffSignal(true, HandoffReason.OUT_OF_SCOPE), notAnswered = true)

        send(id, "Quais são os meus maiores riscos?").andExpect { status { isOk() } }

        assertThat(handedOffEvents(id)).hasSize(1)
        val notices = conversationAs(id, rui, "analyst").get("messages").filter { it.get("role").asString() == "notice" }
        assertThat(notices).hasSize(1)
    }

    @Test
    fun `a requested signal alone only suggests the consultant`() {
        val id = create()
        ai.next = draft("Resposta.", AnswerKind.GUIDANCE, HandoffSignal(true, HandoffReason.REQUESTED))

        send(id, "Quais são os meus maiores riscos?").andExpect {
            jsonPath("$.status") { value("open") }
            jsonPath("$.handoff") { value(null) }
            jsonPath("$.messages[-1:].handoffSuggested") { value(true) }
        }
        assertThat(handedOffEvents(id)).isEmpty()
    }

    @Test
    fun `an answer that tells the person it hands off does, even when the wording had typos`() {
        val id = create()
        ai.next = draft(
            "Vou passar a conversa à equipa de consultoria; vão responder-lhe aqui no chat.", AnswerKind.GUIDANCE,
            HandoffSignal(true, HandoffReason.REQUESTED),
        )

        send(id, "Quero falat com cosultr").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("handed_off") }
        }
        assertThat(handedOffEvents(id)).hasSize(1)
    }

    @Test
    fun `a sensitive topic only suggests the handoff, the conversation stays open`() {
        val id = create()
        ai.next = draft("Há prazos de notificação [NIS2 art. 21].", AnswerKind.LEGAL, HandoffSignal(true, HandoffReason.SENSITIVE_TOPIC))

        send(id, "E se houver uma violação de dados?").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("open") }
            jsonPath("$.handoff") { value(null) }
            jsonPath("$.messages[1].handoffSuggested") { value(true) }
            jsonPath("$.messages[1].answerKind") { value("legal") }
            jsonPath("$.messages[1].heldForReview") { value(false) }
        }

        assertThat(handedOffEvents(id)).isEmpty()
    }

    @Test
    fun `a suggestion the service withdraws changes nothing`() {
        val id = create()
        ai.next = draft(handoff = HandoffSignal(false, HandoffReason.LOW_CONFIDENCE))

        send(id, "Pergunta normal sobre boas práticas").andExpect {
            jsonPath("$.status") { value("open") }
            jsonPath("$.messages[1].handoffSuggested") { value(false) }
        }
    }

    @Test
    fun `the AI gets the page and the actions offer, and the answer carries its kind and the validated cards`() {
        val id = create()
        val action = assetAction()
        ai.next = draft(actions = listOf(action))

        val reply = send(id, "Como registo o servidor?", page = "assets").andExpect {
            status { isOk() }
            jsonPath("$.messages[1].answerKind") { value("guidance") }
            jsonPath("$.messages[1].proposedActions.length()") { value(1) }
        }

        assertThat(ai.asked.single().page).isEqualTo("assets")
        assertThat(ai.asked.single().includeAssistantActions).isTrue()
        val card = body(reply).get("messages").get(1).get("proposedActions").get(0)
        assertThat(card.get("id").asString()).isEqualTo(action.id.toString())
        assertThat(card.get("actionId").asString()).isEqualTo("create-asset")
        assertThat(card.get("kind").asString()).isEqualTo("write")
        assertThat(card.get("state").asString()).isEqualTo("pending")
        assertThat(card.get("personalParams").size()).isZero()
        assertThat(card.get("route").isNull).isTrue()
        assertThat(card.get("request").get("method").asString()).isEqualTo("POST")
        assertThat(card.get("request").get("path").asString()).isEqualTo("/risk-assets/assets")
        assertThat(card.get("request").get("body").get("criticality").asString()).isEqualTo("high")
        assertThat(card.get("params").get("name").asString()).isEqualTo("Servidor")
        // Only the owner confirms: the consultant reading the thread gets no cards.
        handoff(id).andExpect { status { isOk() } }
        assertThat(conversationAs(id, marta, "consultant").get("messages").get(1).get("proposedActions").size()).isZero()
    }

    @Test
    fun `what the person did with an action is stored once and audited without the params`() {
        val id = create()
        val action = assetAction()
        ai.next = draft(actions = listOf(action))
        send(id, "Como registo o servidor?").andExpect { status { isOk() } }

        post("$id/actions/${action.id}/result", """{"outcome":"executed"}""", rui, "analyst").andExpect {
            status { isOk() }
            jsonPath("$.messages[1].proposedActions[0].state") { value("executed") }
        }
        post("$id/actions/${action.id}/result", """{"outcome":"dismissed"}""", rui, "analyst").andExpect { status { isConflict() } }
        post("$id/actions/${action.id}/result", """{"outcome":"executed"}""", rui, "analyst").andExpect { status { isConflict() } }

        assertThat(conversationAs(id, rui, "analyst").get("messages").get(1).get("proposedActions").get(0).get("state").asString()).isEqualTo("executed")
        assertThat(actionsOf(id)).contains("assistant.action-executed").doesNotContain("assistant.action-dismissed")
        val details = jdbc.queryForList(
            "select details::text from audit.audit_event where tenant_id = ? and entity_id = ? and action = 'assistant.action-executed'",
            String::class.java, tenant.value, id,
        ).single()
        assertThat(details).contains(action.id.toString(), id).doesNotContain("Servidor").doesNotContain("risk-assets")
    }

    private fun formAction(name: String?) = assetAction().copy(
        fields = listOf(ProposedField("name", "Nome", "string", true, name, maxLength = 200)),
    )

    private fun statesOf(id: String) = conversationAs(id, rui, "analyst").get("messages")
        .toList().flatMap { it.get("proposedActions").toList() }.map { it.get("state").asString() }

    @Test
    fun `a newer proposal about the same thing replaces the pending card, another thing keeps both`() {
        val id = create()
        ai.next = draft(actions = listOf(formAction("SRV01")))
        send(id, "Regista o SRV01").andExpect { status { isOk() } }
        ai.next = draft(actions = listOf(formAction("SRV02")))
        send(id, "Regista o SRV02").andExpect { status { isOk() } }
        assertThat(statesOf(id)).containsExactly("pending", "pending")

        ai.next = draft(actions = listOf(formAction("srv01")))
        send(id, "Muda a criticidade do SRV01").andExpect { status { isOk() } }

        assertThat(statesOf(id)).containsExactly("superseded", "pending", "pending")
    }

    @Test
    fun `operations the person completes with personal values never replace each other`() {
        val id = create()
        fun invite() = assetAction().copy(actionId = "invite-analyst", params = emptyMap(), personalParams = listOf("email"))
        ai.next = draft(actions = listOf(invite()))
        send(id, "Convida a primeira pessoa").andExpect { status { isOk() } }
        ai.next = draft(actions = listOf(invite()))
        send(id, "Convida a segunda pessoa").andExpect { status { isOk() } }

        assertThat(statesOf(id)).containsExactly("pending", "pending")
    }

    @Test
    fun `a proposal with no subject keeps a filled card, and a named one replaces a blank card`() {
        val id = create()
        ai.next = draft(actions = listOf(formAction("SRV01")))
        send(id, "Regista o SRV01").andExpect { status { isOk() } }
        ai.next = draft(actions = listOf(formAction(null)))
        send(id, "Regista outro servidor").andExpect { status { isOk() } }
        assertThat(statesOf(id)).containsExactly("pending", "pending")

        ai.next = draft(actions = listOf(formAction("SRV02")))
        send(id, "Chama-se SRV02").andExpect { status { isOk() } }

        assertThat(statesOf(id)).containsExactly("pending", "superseded", "pending")
    }

    @Test
    fun `a held proposal replaces the pending card only when the consultant releases it`() {
        val id = create()
        ai.next = draft(actions = listOf(formAction("SRV01")))
        send(id, "Regista o SRV01").andExpect { status { isOk() } }
        ai.next = draft(actions = listOf(formAction("SRV01")))
        send(id, "Escreve uma carta à CNPD sobre o SRV01").andExpect { status { isOk() } }
        assertThat(statesOf(id)).containsExactly("pending")

        review(id).andExpect { status { isOk() } }

        assertThat(statesOf(id)).containsExactly("superseded", "pending")
    }

    @Test
    fun `a write already made is recorded even when a newer card replaced it meanwhile`() {
        val id = create()
        val action = formAction("SRV01")
        ai.next = draft(actions = listOf(action))
        send(id, "Regista o SRV01").andExpect { status { isOk() } }
        ai.next = draft(actions = listOf(formAction("SRV01")))
        send(id, "Muda a criticidade").andExpect { status { isOk() } }

        post("$id/actions/${action.id}/result", """{"outcome":"dismissed"}""", rui, "analyst")
            .andExpect { status { isConflict() } }
        post("$id/actions/${action.id}/result", """{"outcome":"executed"}""", rui, "analyst")
            .andExpect { status { isOk() } }

        assertThat(statesOf(id)).containsExactly("executed", "pending")
    }

    @Test
    fun `the values the person confirmed are what the card shows afterwards, and superseded is not an outcome`() {
        val id = create()
        val action = formAction("Servidor")
        ai.next = draft(actions = listOf(action))
        send(id, "Regista o servidor").andExpect { status { isOk() } }

        post("$id/actions/${action.id}/result", """{"outcome":"superseded"}""", rui, "analyst")
            .andExpect { status { isUnprocessableContent() } }
        post("$id/actions/${action.id}/result", """{"outcome":"executed","params":{"name":"Servidor novo","owner":"Ana"}}""", rui, "analyst")
            .andExpect {
                status { isOk() }
                jsonPath("$.messages[1].proposedActions[0].resultRoute") { value("assets") }
                jsonPath("$.messages[1].proposedActions[0].fields[0].value") { value("Servidor novo") }
                jsonPath("$.messages[1].proposedActions[0].params.name") { value("Servidor novo") }
            }
    }

    @Test
    fun `an action result needs a known action, a valid outcome and the owner`() {
        val id = create()
        val action = assetAction()
        ai.next = draft(actions = listOf(action))
        send(id, "Como registo o servidor?").andExpect { status { isOk() } }

        post("$id/actions/${UUID.randomUUID()}/result", """{"outcome":"executed"}""", rui, "analyst").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("ACTION_NOT_FOUND") }
        }
        post("$id/actions/${action.id}/result", """{"outcome":"pending"}""", rui, "analyst").andExpect { status { isUnprocessableContent() } }
        post("$id/actions/${action.id}/result", """{"outcome":"deleted"}""", rui, "analyst").andExpect { status { isUnprocessableContent() } }
        post("$id/actions/${action.id}/result", """{"outcome":"executed"}""", pedro, "analyst").andExpect { status { isNotFound() } }
        post("$id/actions/${action.id}/result", """{"outcome":"failed"}""", rui, "analyst").andExpect {
            status { isOk() }
            jsonPath("$.messages[1].proposedActions[0].state") { value("failed") }
        }
    }

    @Test
    fun `a consultant replies in a handed-off conversation and the person reads it`() {
        val id = create()
        handoff(id).andExpect { status { isOk() } }

        reply(id, "Olá, já vi o seu caso.").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("handed_off") }
            jsonPath("$.messages[-1:].role") { value("consultant") }
        }

        val mine = conversationAs(id, rui, "analyst").get("messages")
        assertThat(mine.last().get("text").asString()).isEqualTo("Olá, já vi o seu caso.")
        assertThat(events.stream(ConversationConsultantReplied::class.java).filter { it.conversationId.toString() == id }.count()).isEqualTo(1)
        val audited = jdbc.queryForList(
            "select coalesce(details::text, '') from audit.audit_event where tenant_id = ? and entity_id = ?", String::class.java, tenant.value, id,
        )
        assertThat(audited).noneMatch { it.orEmpty().contains("já vi") }
        assertThat(actionsOf(id)).contains("assistant.consultant-replied")
    }

    @Test
    fun `a reply needs a consultant, a handed-off conversation, and never the consultant's own`() {
        val id = create()
        // Not handed off: an open conversation is the person's alone, so for a consultant it does not exist.
        reply(id, "Olá").andExpect { status { isNotFound() } }
        handoff(id).andExpect { status { isOk() } }
        // Not a consultant: no `conversation:review`.
        reply(id, "Olá", sub = pedro, role = "responsible").andExpect { status { isForbidden() } }
        reply(id, "Olá", sub = rui, role = "analyst").andExpect { status { isForbidden() } }
        // Empty text.
        reply(id, "  ").andExpect { status { isUnprocessableContent() } }
        // The consultant's own conversation: another consultant must answer.
        val own = create(marta, "consultant")
        handoff(own, sub = marta, role = "consultant").andExpect { status { isOk() } }
        reply(own, "Olá", sub = marta).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("CONVERSATION_SELF_REVIEW") }
        }
        handback(own, sub = marta).andExpect { status { isForbidden() } }
        reply(own, "Olá", sub = "ines-" + UUID.randomUUID()).andExpect { status { isOk() } }
        // A conversation that does not exist, or is another person's and not handed off.
        reply(UUID.randomUUID().toString(), "Olá").andExpect { status { isNotFound() } }
        val private = create(pedro, "analyst")
        reply(private, "Olá").andExpect { status { isNotFound() } }
    }

    @Test
    fun `handing back returns the conversation to the assistant, which answers again`() {
        val id = create()
        send(id, "Pergunta antes").andExpect { status { isOk() } }
        handoff(id).andExpect { status { isOk() } }
        reply(id, "Já tratei disto.").andExpect { status { isOk() } }
        ai.asked.clear()

        handback(id).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("reviewed") }
            jsonPath("$.handoff.active") { value(false) }
            jsonPath("$.handoff.reason") { value("requested") }
            jsonPath("$.messages[-1:].role") { value("notice") }
        }
        handback(id).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("CONVERSATION_NOT_HANDED_OFF") }
        }
        reply(id, "Mais uma").andExpect { status { isConflict() } }
        assertThat(events.stream(ConversationHandedBack::class.java).filter { it.conversationId.toString() == id }.count()).isEqualTo(1)

        send(id, "E agora outra pergunta?").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("reviewed") }
            jsonPath("$.messages[-1:].role") { value("assistant") }
        }

        // The consultant's text and the platform's notices are never sent to the AI.
        val turns = ai.asked.single().history
        assertThat(turns.map { it.text }).containsExactly("Pergunta antes", "Resposta [NIS2 art. 21]")
        assertThat(actionsOf(id)).contains("assistant.conversation-handed-back")
        // Asking for a person again hands the conversation off again.
        send(id, "Quero falar com o consultor outra vez").andExpect { jsonPath("$.status") { value("handed_off") } }
        assertThat(handedOffEvents(id)).hasSize(2)
    }

    @Test
    fun `a handed-off conversation can be handed back with a reply still held`() {
        val id = create()
        ai.next = draft("Talvez.", AnswerKind.GUIDANCE)
        send(id, "Escreve uma carta à CNPD").andExpect { status { isOk() } }
        handoff(id).andExpect { status { isOk() } }

        // The held reply must stay reachable for review.
        handback(id).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("awaiting_review") }
        }
        review(id).andExpect { status { isOk() }; jsonPath("$.status") { value("reviewed") } }
    }

    @Test
    fun `asking for a person with a reply held shows it to the consultant only, until it is reviewed`() {
        val id = create()
        ai.next = draft("Rascunho retido.", AnswerKind.GUIDANCE)
        send(id, "Escreve uma carta à CNPD").andExpect { status { isOk() } }

        fun texts(sub: String, role: String) = conversationAs(id, sub, role).get("messages").toList().map { it.path("text").asString("") }

        handoff(id).andExpect { status { isOk() } }
        assertThat(texts(marta, "consultant")).contains("Rascunho retido.")
        assertThat(texts(rui, "analyst")).doesNotContain("Rascunho retido.")

        handback(id).andExpect { jsonPath("$.status") { value("awaiting_review") } }
        assertThat(texts(rui, "analyst")).doesNotContain("Rascunho retido.")
        review(id).andExpect { status { isOk() } }
        assertThat(texts(rui, "analyst")).contains("Rascunho retido.")
    }

    @Test
    fun `review refuses a handed-off conversation with nothing held`() {
        val id = create()
        handoff(id).andExpect { status { isOk() } }

        review(id).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("CONVERSATION_NOT_AWAITING_REVIEW") }
        }
    }

    @Test
    fun `a page that is not a route is refused before the AI is called`() {
        val id = create()

        send(id, "Pergunta válida", page = "risks?x=1").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.errors[0].field") { value("page.route") }
        }
        send(id, "Pergunta válida", page = "a".repeat(201)).andExpect { status { isUnprocessableContent() } }

        assertThat(ai.asked).isEmpty()
        send(id, "Pergunta válida", page = "assessment/results").andExpect { status { isOk() } }
        assertThat(ai.asked.single().page).isEqualTo("assessment/results")
    }

    @Test
    fun `the person's list shows the handoff and a consultant's list includes handed-off conversations`() {
        val id = create()
        handoff(id).andExpect { status { isOk() } }

        val mine = conversationAs(id, rui, "analyst")
        assertThat(mine.get("handoff").get("reason").asString()).isEqualTo("requested")
        assertThat(mine.get("handoff").get("active").asBoolean()).isTrue()
        assertThat(mine.get("handoff").get("at").asString()).isNotBlank()
        val seen = conversationAs(id, marta, "consultant")
        assertThat(seen.get("status").asString()).isEqualTo("handed_off")
    }

    @Test
    fun `retention deletes a handed-off conversation like any other once it is inactive`() {
        val id = create()
        send(id, "Quero falar com um consultor").andExpect { status { isOk() } }
        jdbc.update("update core.assistant_conversation set last_activity_at = now() - interval '181 days' where id = ?", UUID.fromString(id))

        val deleted = java.util.concurrent.CompletableFuture.supplyAsync { tenants.runAs(tenant) { retention.purgeCurrent() } }.join()

        assertThat(deleted).isGreaterThanOrEqualTo(1)
        assertThat(jdbc.queryForObject("select count(*) from core.assistant_conversation where id = ?", Int::class.java, UUID.fromString(id))).isZero()
        assertThat(jdbc.queryForObject("select count(*) from core.assistant_message where conversation_id = ?", Int::class.java, UUID.fromString(id))).isZero()
    }
}
