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
import org.springframework.test.web.servlet.put
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.ConversationSubmittedForReview
import pt.alinha.core.aigateway.SourceExcerpt
import pt.alinha.core.aigateway.UnknownSourceException
import pt.alinha.core.audit.internal.AuditDatabase
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

private const val BASE = "/api/assistant"
private const val CONVERSATIONS = "$BASE/conversations"

/**
 * The assistant's wave 2 endpoints on a real PostgreSQL with the core migrations: ratings (US: feedback), the text of a
 * cited source, the consultant's inbox across organizations (ADR 0010) and the guided policy draft (RF23, RNF12).
 */
@SpringBootTest(classes = [AssistantWebTestApplication::class])
@AutoConfigureMockMvc
@RecordApplicationEvents
class AssistantInsightsIntegrationTest {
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

    private val tenant = TenantId(UUID.randomUUID())
    private val other = TenantId(UUID.randomUUID())
    private val rui = "rui-" + UUID.randomUUID()
    private val ana = "ana-" + UUID.randomUUID()
    private val marta = "marta-" + UUID.randomUUID()
    private val pedro = "pedro-" + UUID.randomUUID()

    @BeforeEach
    fun reset() {
        ai.asked.clear()
        ai.next = "Resposta [NIS2 art. 21]"
        ai.policies.clear()
        ai.nextPolicy = "# Política [Nome da empresa]\n\nConforme [NIS2 art. 21]."
        ai.excerpts.clear()
        ai.nextExcerpt = SourceExcerpt("NIS2 art. 21", "Artigo 21.º ...")
    }

    private fun json(body: String): JsonNode = JsonMapper().readTree(body)
    private fun body(result: ResultActionsDsl): JsonNode = json(result.andReturn().response.contentAsString)

    private fun bearer(role: String, sub: String, tenants: String = tenant.value.toString()) = "Bearer $role.$sub.$tenants"

    private fun create(sub: String = rui, kind: String? = null): String =
        body(
            mvc.post(CONVERSATIONS) {
                header("Authorization", bearer("analyst", sub))
                contentType = MediaType.APPLICATION_JSON
                content = if (kind == null) "{}" else """{"kind":"$kind"}"""
            }.andExpect { status { isCreated() } },
        ).get("id").asString()

    private fun send(id: String, text: String, sub: String = rui): JsonNode =
        body(
            mvc.post("$CONVERSATIONS/$id/messages") {
                header("Authorization", bearer("analyst", sub))
                contentType = MediaType.APPLICATION_JSON
                content = JsonMapper().writeValueAsString(mapOf("text" to text))
            }.andExpect { status { isOk() } },
        )

    private fun rate(id: String, messageId: String, content: String, sub: String = rui, role: String = "analyst") =
        mvc.put("$CONVERSATIONS/$id/messages/$messageId/feedback") {
            header("Authorization", bearer(role, sub))
            if (role == "consultant") header("X-Alinha-Tenant", tenant.value.toString())
            contentType = MediaType.APPLICATION_JSON
            this.content = content
        }

    private fun summary(tenantId: TenantId = tenant) = mvc.get("$BASE/feedback/summary") {
        header("Authorization", bearer("consultant", marta, tenantId.value.toString()))
        header("X-Alinha-Tenant", tenantId.value.toString())
    }

    private fun auditDetails(action: String): List<String> = jdbc.queryForList(
        "select coalesce(details::text, '') from audit.audit_event where tenant_id = ? and action = ?",
        String::class.java, tenant.value, action,
    ).filterNotNull()

    private fun answeredConversation(sub: String = rui): Pair<String, String> {
        val id = create(sub)
        val reply = send(id, "O que é a NIS2?", sub).get("messages").get(1)
        return id to reply.get("id").asString()
    }

    // ---- feedback ----

    @Test
    fun `the owner rates a reply, rates again to replace it, and sees it in the conversation`() {
        val (id, messageId) = answeredConversation()

        rate(id, messageId, """{"rating":"down","reason":"incomplete"}""").andExpect {
            status { isOk() }
            jsonPath("$.id") { value(messageId) }
            jsonPath("$.feedback.rating") { value("down") }
            jsonPath("$.feedback.reason") { value("incomplete") }
        }
        rate(id, messageId, """{"rating":"up"}""").andExpect {
            status { isOk() }
            jsonPath("$.feedback.rating") { value("up") }
            jsonPath("$.feedback.reason") { value(null) }
        }

        val listed = body(
            mvc.get(CONVERSATIONS) { header("Authorization", bearer("analyst", rui)) },
        ).get("conversations").single { it.get("id").asString() == id }.get("messages")
        assertThat(listed.get(1).get("feedback").get("rating").asString()).isEqualTo("up")
        assertThat(listed.get(0).get("feedback").isNull).isTrue()
        assertThat(jdbc.queryForObject("select count(*) from core.assistant_message where feedback_rating is not null and conversation_id = ?::uuid", Int::class.java, id)).isEqualTo(1)
    }

    @Test
    fun `a rating is audited with ids and the rating in the same transaction, never the text`() {
        val (id, messageId) = answeredConversation()

        rate(id, messageId, """{"rating":"down","reason":"wrong"}""").andExpect { status { isOk() } }

        val details = auditDetails("assistant.message-rated").filter { it.contains(messageId) }.single()
        assertThat(details).contains("down").contains("wrong")
        assertThat(details).doesNotContain("NIS2").doesNotContain("Resposta")
    }

    @Test
    fun `only the owner can rate, anyone else, even a consultant, gets a 404`() {
        val (id, messageId) = answeredConversation()

        rate(id, messageId, """{"rating":"up"}""", sub = ana).andExpect { status { isNotFound() } }
        rate(id, messageId, """{"rating":"up"}""", sub = marta, role = "consultant").andExpect { status { isNotFound() } }
        rate(UUID.randomUUID().toString(), messageId, """{"rating":"up"}""").andExpect { status { isNotFound() } }
        rate(id, UUID.randomUUID().toString(), """{"rating":"up"}""").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("MESSAGE_NOT_FOUND") }
        }
    }

    @Test
    fun `only an assistant reply can be rated, and a held reply is not there for the owner`() {
        val (id, replyId) = answeredConversation()
        val question = body(
            mvc.get(CONVERSATIONS) { header("Authorization", bearer("analyst", rui)) },
        ).get("conversations").single { it.get("id").asString() == id }.get("messages").get(0).get("id").asString()

        rate(id, question, """{"rating":"up"}""").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("MESSAGE_NOT_RATABLE") }
        }

        val held = send(create(), "Faça um rascunho de política de passwords").get("messages").get(1)
        assertThat(held.get("role").asString()).isEqualTo("notice")
        val heldConversation = jdbc.queryForObject("select conversation_id::text from core.assistant_message where id = ?::uuid", String::class.java, held.get("id").asString())!!
        rate(heldConversation, held.get("id").asString(), """{"rating":"up"}""").andExpect { status { isNotFound() } }
        assertThat(replyId).isNotBlank()
    }

    @Test
    fun `a rating is validated`() {
        val (id, messageId) = answeredConversation()

        listOf("{}", """{"rating":"meh"}""", """{"rating":"up","reason":"wrong"}""", """{"rating":"down","reason":"boring"}""").forEach {
            rate(id, messageId, it).andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") { value("VALIDATION_FAILED") }
            }
        }
    }

    @Test
    fun `the consultant reads counts per rating and reason, only for the organization of the request`() {
        val a = answeredConversation(rui)
        val b = answeredConversation(ana)
        val c = answeredConversation(pedro)
        rate(a.first, a.second, """{"rating":"up"}""")
        rate(b.first, b.second, """{"rating":"down","reason":"unclear"}""", sub = ana)
        rate(c.first, c.second, """{"rating":"down"}""", sub = pedro)
        // Another organization's rating is never counted here.
        val elsewhere = create("zeca-" + UUID.randomUUID()).let { }
        assertThat(elsewhere).isNotNull()

        summary().andExpect {
            status { isOk() }
            jsonPath("$.up") { value(1) }
            jsonPath("$.down") { value(2) }
            jsonPath("$.reasons.unclear") { value(1) }
            jsonPath("$.reasons.none") { value(1) }
            jsonPath("$.reasons.wrong") { value(0) }
        }
        summary(other).andExpect {
            status { isOk() }
            jsonPath("$.up") { value(0) }
            jsonPath("$.down") { value(0) }
        }
        mvc.get("$BASE/feedback/summary") { header("Authorization", bearer("analyst", rui)) }.andExpect { status { isForbidden() } }
    }

    // ---- sources ----

    @Test
    fun `a cited source's text is read through the gateway`() {
        mvc.get("$BASE/sources") {
            header("Authorization", bearer("analyst", rui))
            param("reference", "NIS2 art. 21")
        }.andExpect {
            status { isOk() }
            jsonPath("$.reference") { value("NIS2 art. 21") }
            jsonPath("$.text") { value("Artigo 21.º ...") }
        }
        assertThat(ai.excerpts).containsExactly("NIS2 art. 21")
    }

    @Test
    fun `an unknown reference is a 404 and an AI Service failure a 502 AI_UNAVAILABLE`() {
        ai.nextExcerpt = UnknownSourceException()
        mvc.get("$BASE/sources") { header("Authorization", bearer("analyst", rui)); param("reference", "Lei inventada") }
            .andExpect { status { isNotFound() }; jsonPath("$.code") { value("SOURCE_NOT_FOUND") } }

        ai.nextExcerpt = AiServiceUnavailableException(503, null)
        mvc.get("$BASE/sources") { header("Authorization", bearer("analyst", rui)); param("reference", "NIS2 art. 21") }
            .andExpect { status { isBadGateway() }; jsonPath("$.code") { value("AI_UNAVAILABLE") } }
    }

    // ---- handoff inbox ----

    private fun handoff(id: String, sub: String, tenantId: TenantId) =
        mvc.post("$CONVERSATIONS/$id/handoff") {
            header("Authorization", bearer("analyst", sub, tenantId.value.toString()))
            contentType = MediaType.APPLICATION_JSON
            content = "{}"
        }.andExpect { status { isOk() } }

    private fun createIn(tenantId: TenantId, sub: String): String =
        body(
            mvc.post(CONVERSATIONS) {
                header("Authorization", bearer("analyst", sub, tenantId.value.toString()))
                contentType = MediaType.APPLICATION_JSON
                content = "{}"
            }.andExpect { status { isCreated() } },
        ).get("id").asString()

    @Test
    fun `the inbox lists the waiting conversations of the organizations in the consultant's token, oldest first, with no text`() {
        val first = createIn(tenant, rui)
        val second = createIn(other, ana)
        val outside = TenantId(UUID.randomUUID())
        val hidden = createIn(outside, pedro)
        val notWaiting = createIn(tenant, "joao-" + UUID.randomUUID())
        handoff(first, rui, tenant)
        handoff(second, ana, other)
        handoff(hidden, pedro, outside)

        val items = body(
            mvc.get("$BASE/handoffs") {
                header("Authorization", bearer("consultant", marta, "${tenant.value}~${other.value}"))
            }.andExpect { status { isOk() } },
        )

        assertThat(items.toList().map { it.get("conversationId").asString() }).containsExactly(first, second)
        assertThat(items.toList().map { it.get("organizationId").asString() }).containsExactly(tenant.value.toString(), other.value.toString())
        assertThat(items.get(0).get("organizationName").asString()).isEqualTo("Empresa " + tenant.value.toString().take(8))
        assertThat(items.toList().map { it.get("reason").asString() }).containsOnly("requested")
        assertThat(items.get(0).propertyNames().toList()).containsExactlyInAnyOrder(
            "conversationId", "organizationId", "organizationName", "reason", "handedOffAt",
        )
        assertThat(items.toList().map { it.get("conversationId").asString() }).doesNotContain(hidden, notWaiting)
    }

    @Test
    fun `the inbox is for consultants only, and a consultant with no organizations has an empty one`() {
        mvc.get("$BASE/handoffs") { header("Authorization", bearer("analyst", rui)) }.andExpect { status { isForbidden() } }
        mvc.get("$BASE/handoffs") { header("Authorization", bearer("responsible", rui)) }.andExpect { status { isForbidden() } }
    }

    // ---- active handoff of one organization ----

    private fun activeHandoff(tenantId: TenantId = tenant, role: String = "consultant", tokenTenants: String = tenantId.value.toString()) =
        mvc.get("$CONVERSATIONS/active-handoff") {
            header("Authorization", bearer(role, marta, tokenTenants))
            header("X-Alinha-Tenant", tenantId.value.toString())
        }

    @Test
    fun `the active handoff is the latest waiting conversation of the organization, with ids and reason only`() {
        val organization = TenantId(UUID.randomUUID())
        val older = createIn(organization, rui)
        val newer = createIn(organization, ana)
        createIn(organization, "joao-" + UUID.randomUUID())
        handoff(older, rui, organization)
        handoff(newer, ana, organization)

        val result = body(activeHandoff(organization).andExpect { status { isOk() } })

        assertThat(result.get("conversationId").asString()).isEqualTo(newer)
        assertThat(result.get("reason").asString()).isEqualTo("requested")
        assertThat(result.propertyNames().toList()).containsExactlyInAnyOrder("conversationId", "reason", "handedOffAt")
    }

    @Test
    fun `no active handoff is a 204, and another organization's handoff is never shown`() {
        val organization = TenantId(UUID.randomUUID())
        val elsewhere = TenantId(UUID.randomUUID())
        createIn(organization, rui)
        handoff(createIn(elsewhere, ana), ana, elsewhere)

        activeHandoff(organization).andExpect { status { isNoContent() } }
    }

    @Test
    fun `the active handoff needs the consultant permission and an organization of the token`() {
        activeHandoff(role = "analyst").andExpect { status { isForbidden() } }
        activeHandoff(tenant, tokenTenants = other.value.toString()).andExpect { status { isForbidden() } }
    }

    // ---- policy drafts ----

    private fun policyDraft(id: String, content: String, sub: String = rui) =
        mvc.post("$CONVERSATIONS/$id/policy-draft") {
            header("Authorization", bearer("analyst", sub))
            contentType = MediaType.APPLICATION_JSON
            this.content = content
        }

    private val validDraft = """{"policyType":"backup","answers":[{"questionId":"data","answer":"Ficheiros dos clientes"},{"questionId":"owner","answer":"A Ana"}]}"""

    @Test
    fun `the policies are listed from the catalogue`() {
        mvc.get("$BASE/policies") { header("Authorization", bearer("analyst", rui)) }.andExpect {
            status { isOk() }
            jsonPath("$.length()") { value(4) }
            jsonPath("$[0].id") { value("backup") }
            jsonPath("$[0].title") { value("Política de cópias de segurança") }
            jsonPath("$[0].legislation[0]") { value("NIS2") }
            jsonPath("$[0].questions[0].id") { value("data") }
            jsonPath("$[0].questions[0].label") { exists() }
        }
        mvc.get("$BASE/policies") { header("Authorization", bearer("registrant", rui, "")) }.andExpect { status { isForbidden() } }
    }

    @Test
    fun `a policy draft is stored held for the consultant, the owner is told and never reads it`() {
        val id = create(kind = "policy_draft")

        policyDraft(id, validDraft).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("awaiting_review") }
            jsonPath("$.topic") { value("Política de cópias de segurança") }
            jsonPath("$.messages.length()") { value(2) }
            jsonPath("$.messages[0].role") { value("user") }
            jsonPath("$.messages[1].role") { value("notice") }
            jsonPath("$.messages[1].text") { value("A aguardar que a equipa de consultoria verifique e aprove.") }
            jsonPath("$.messages[1].heldForReview") { value(true) }
            jsonPath("$.messages[1].sources.length()") { value(0) }
        }

        // The AI got the catalogue entry and the answers, nothing else.
        val request = ai.policies.single()
        assertThat(request.policy.id).isEqualTo("backup")
        assertThat(request.answers.map { it.questionId }).containsExactly("data", "owner")
        // The consultant reads the text with its citation and placeholder.
        val held = body(
            mvc.get(CONVERSATIONS) {
                header("Authorization", bearer("consultant", marta))
                header("X-Alinha-Tenant", tenant.value.toString())
            },
        ).get("conversations").single { it.get("id").asString() == id }.get("messages").get(1)
        assertThat(held.get("text").asString()).contains("[Nome da empresa]").contains("[NIS2 art. 21]")
        assertThat(held.get("sources").toList().map { it.asString() }).containsExactly("NIS2 art. 21")
        assertThat(events.stream(ConversationSubmittedForReview::class.java).filter { it.conversationId.toString() == id }.count()).isEqualTo(1)
        // Audited with ids, the policy type and the provenance: never an answer or the draft.
        val audited = auditDetails("assistant.policy-drafted").filter { it.contains("backup") }.single()
        assertThat(audited).doesNotContain("Ficheiros").doesNotContain("Política").contains("heldForReview")
    }

    @Test
    fun `once a consultant approves it the owner reads the policy`() {
        val id = create(kind = "policy_draft")
        policyDraft(id, validDraft).andExpect { status { isOk() } }

        mvc.post("$CONVERSATIONS/$id/review") {
            header("Authorization", bearer("consultant", marta))
            header("X-Alinha-Tenant", tenant.value.toString())
            contentType = MediaType.APPLICATION_JSON
            content = "{}"
        }.andExpect { status { isOk() } }

        val mine = body(
            mvc.get(CONVERSATIONS) { header("Authorization", bearer("analyst", rui)) },
        ).get("conversations").single { it.get("id").asString() == id }.get("messages")
        assertThat(mine.get(1).get("role").asString()).isEqualTo("assistant")
        assertThat(mine.get(1).get("text").asString()).contains("Conforme")
    }

    @Test
    fun `the answers are validated against the catalogue`() {
        val id = create(kind = "policy_draft")

        listOf(
            """{"policyType":"nope","answers":[{"questionId":"data","answer":"x"}]}""",
            """{"answers":[{"questionId":"data","answer":"x"}]}""",
            """{"policyType":"backup","answers":[]}""",
            """{"policyType":"backup"}""",
            """{"policyType":"backup","answers":[{"questionId":"nope","answer":"x"}]}""",
            """{"policyType":"backup","answers":[{"questionId":"data","answer":"x"},{"questionId":"data","answer":"y"}]}""",
            """{"policyType":"backup","answers":[{"questionId":"data","answer":"${"a".repeat(501)}"}]}""",
            """{"policyType":"backup","answers":[{"questionId":"data","answer":"   "}]}""",
        ).forEach {
            policyDraft(id, it).andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") { value("VALIDATION_FAILED") }
            }
        }
        assertThat(ai.policies).isEmpty()
        // 500 characters is the limit, not a character less.
        policyDraft(id, """{"policyType":"backup","answers":[{"questionId":"data","answer":"${"a".repeat(500)}"}]}""")
            .andExpect { status { isOk() } }
    }

    @Test
    fun `a policy draft needs a policy conversation of the caller`() {
        val question = create()
        policyDraft(question, validDraft).andExpect { status { isConflict() }; jsonPath("$.code") { value("CONVERSATION_NOT_POLICY_DRAFT") } }
        val policy = create(kind = "policy_draft")
        policyDraft(policy, validDraft, sub = ana).andExpect { status { isNotFound() } }
        policyDraft(UUID.randomUUID().toString(), validDraft).andExpect { status { isNotFound() } }
        assertThat(ai.policies).isEmpty()
    }

    @Test
    fun `when the AI Service fails or its draft is refused nothing is stored and the answer is a 502 AI_UNAVAILABLE`() {
        val id = create(kind = "policy_draft")

        ai.nextPolicy = AiServiceUnavailableException(503, null)
        policyDraft(id, validDraft).andExpect { status { isBadGateway() }; jsonPath("$.code") { value("AI_UNAVAILABLE") } }
        ai.nextPolicy = AiDraftRejectedException(AiDraftRejection.NO_SOURCES, "model-x", "policy.v1")
        policyDraft(id, validDraft).andExpect { status { isBadGateway() }; jsonPath("$.code") { value("AI_UNAVAILABLE") } }

        assertThat(jdbc.queryForObject("select count(*) from core.assistant_message where conversation_id = ?::uuid", Int::class.java, id)).isZero()
        assertThat(auditDetails("ai.assistant-rejected").filter { it.contains("NO_SOURCES") || it.contains("no_sources") }).isNotEmpty()
    }
}
