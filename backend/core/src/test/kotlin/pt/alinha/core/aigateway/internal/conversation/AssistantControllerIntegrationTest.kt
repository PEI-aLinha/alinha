package pt.alinha.core.aigateway.internal.conversation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.persistence.autoconfigure.EntityScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.data.jpa.repository.config.EnableJpaRepositories
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.event.ApplicationEvents
import org.springframework.test.context.event.RecordApplicationEvents
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import pt.alinha.core.aigateway.ConversationReviewed
import pt.alinha.core.aigateway.ConversationSubmittedForReview
import pt.alinha.core.access.internal.AccessWebConfig
import pt.alinha.core.access.internal.RequiresPermissionInterceptor
import pt.alinha.core.access.internal.RolePermissionRegistry
import pt.alinha.core.access.internal.SecurityConfig
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantContextProvider
import pt.alinha.core.aigateway.internal.AssistantActions
import pt.alinha.core.aigateway.AssistantContextSection
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiGateway
import pt.alinha.core.aigateway.AiPolicyRequest
import pt.alinha.core.aigateway.SourceExcerpt
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AiRequest
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.aigateway.AiTurn
import pt.alinha.core.aigateway.AiTurnRole
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.audit.internal.AuditActor
import pt.alinha.core.audit.internal.AuditDatabase
import pt.alinha.core.audit.internal.JpaAuditTrail
import pt.alinha.core.registry.PluginRegistry
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.TenantContext
import pt.alinha.core.tenant.internal.AssignedTenantReader
import pt.alinha.core.tenant.internal.CorrelationIdFilter
import pt.alinha.core.tenant.internal.HibernateTenantResolver
import pt.alinha.core.tenant.internal.JwtTenantContext
import pt.alinha.core.tenant.internal.ScopedCorrelationContext
import pt.alinha.core.tenant.internal.TenantJobRunner
import pt.alinha.core.tenant.internal.TenantResolutionInterceptor
import pt.alinha.core.tenant.internal.TenantWebConfig
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CopyOnWriteArrayList

private const val CONVERSATIONS = "/api/assistant/conversations"

/**
 * A scripted AI Gateway: records every question and answers with [next], or throws it when it is an exception. Like
 * the real gateway, [recordProvenance] accepts only a draft this gateway returned (alinha#237): a stub that accepted
 * anything hid a 500 on every chat send (PR #353).
 */
class StubAiGateway(private val audit: AuditTrail) : AiGateway {
    val asked = CopyOnWriteArrayList<AiQuestionRequest>()
    @Volatile var next: Any = "Resposta [NIS2 art. 21]"
    private val returned: MutableSet<AiDraft> = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))

    override fun ask(request: AiQuestionRequest): AiDraft {
        asked += request
        val planned = next
        if (planned is RuntimeException) throw planned
        if (planned is AiDraft) return planned.also { returned += it }
        return AiDraft(planned as String, "model-x", "question.v2", listOf("NIS2 art. 21"), Instant.now(), requiresHumanReview = false)
            .also { returned += it }
    }

    override fun recordProvenance(draft: AiDraft, task: AiTask, entityType: String, entityId: String) {
        require(draft in returned) { "provenance is recorded only for a draft this gateway returned" }
        audit.record("ai.draft.created", entityType, entityId, mapOf("task" to task.wireName), draft.provenance())
    }

    val policies = CopyOnWriteArrayList<AiPolicyRequest>()
    @Volatile var nextPolicy: Any = "# Política [Nome da empresa]\n\nConforme [NIS2 art. 21]."
    val excerpts = CopyOnWriteArrayList<String>()
    @Volatile var nextExcerpt: Any = SourceExcerpt("NIS2 art. 21", "Artigo 21.º ...")

    override fun draftPolicy(request: AiPolicyRequest): AiDraft {
        policies += request
        val planned = nextPolicy
        if (planned is RuntimeException) throw planned
        return AiDraft(planned as String, "model-x", "policy.v1", listOf("NIS2 art. 21"), Instant.now(), requiresHumanReview = true)
            .also { returned += it }
    }

    override fun excerpt(reference: String): SourceExcerpt {
        excerpts += reference
        val planned = nextExcerpt
        if (planned is RuntimeException) throw planned
        return planned as SourceExcerpt
    }

    override fun draft(request: AiRequest): AiDraft = throw UnsupportedOperationException()
    override fun requestDraft(request: AiRequest, requestedBy: String, entityType: String, entityId: String): UUID =
        throw UnsupportedOperationException()
}

/** #350, ADR 0016: stored conversations, history sent to the AI, replies held for the consultant. */
@SpringBootTest(classes = [AssistantWebTestApplication::class])
@AutoConfigureMockMvc
@RecordApplicationEvents
class AssistantControllerIntegrationTest {
    companion object {
        @DynamicPropertySource
        @JvmStatic
        fun properties(registry: DynamicPropertyRegistry) {
            // The core tests' shared PostgreSQL (one container per JVM, small pool), with the real core migrations.
            AuditDatabase.register(registry)
            registry.add("spring.jpa.open-in-view") { "false" }
            registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri") { "https://keycloak.test/realms/alinha" }
            registry.add("spring.security.oauth2.resourceserver.jwt.audiences") { "alinha-api" }
            registry.add("alinha.assistant.consultant-email") { "consultoria@alinha.pt" }
        }
    }

    @Autowired private lateinit var mvc: MockMvc
    @Autowired private lateinit var ai: StubAiGateway
    @Autowired private lateinit var jdbc: JdbcTemplate
    @Autowired private lateinit var tenants: TenantContext
    @Autowired private lateinit var retention: ConversationRetention
    @Autowired private lateinit var repository: ConversationRepository
    @Autowired private lateinit var events: ApplicationEvents

    private val tenant = TenantId(UUID.randomUUID())
    private val rui = "rui-" + UUID.randomUUID()
    private val ana = "ana-" + UUID.randomUUID()
    private val marta = "marta-" + UUID.randomUUID()

    @BeforeEach
    fun reset() {
        ai.asked.clear()
        ai.next = "Resposta [NIS2 art. 21]"
    }

    private fun bearer(role: String, sub: String, tenantId: TenantId = tenant) = "Bearer $role.$sub.${tenantId.value}"

    private fun json(body: String): JsonNode = JsonMapper().readTree(body)

    private fun create(sub: String = rui, role: String = "analyst", kind: String? = null, tenantId: TenantId = tenant): String {
        val body = mvc.post(CONVERSATIONS) {
            header("Authorization", bearer(role, sub, tenantId))
            if (role == "consultant") header("X-Alinha-Tenant", tenantId.value.toString())
            contentType = MediaType.APPLICATION_JSON
            content = if (kind == null) "{}" else """{"kind":"$kind"}"""
        }.andExpect { status { isCreated() } }.andReturn().response.contentAsString
        return json(body).get("id").asString()
    }

    private fun send(id: String, text: String, sub: String = rui, role: String = "analyst") =
        mvc.post("$CONVERSATIONS/$id/messages") {
            header("Authorization", bearer(role, sub))
            if (role == "consultant") header("X-Alinha-Tenant", tenant.value.toString())
            contentType = MediaType.APPLICATION_JSON
            content = JsonMapper().writeValueAsString(mapOf("text" to text))
        }

    private fun review(id: String, sub: String = marta, body: String = "{}") =
        mvc.post("$CONVERSATIONS/$id/review") {
            header("Authorization", bearer("consultant", sub))
            header("X-Alinha-Tenant", tenant.value.toString())
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    private fun reviewedEvents(id: String) =
        events.stream(ConversationReviewed::class.java).filter { it.conversationId.toString() == id }.count()

    private fun list(sub: String, role: String): JsonNode =
        json(
            mvc.get(CONVERSATIONS) {
                header("Authorization", bearer(role, sub))
                if (role == "consultant") header("X-Alinha-Tenant", tenant.value.toString())
            }
                .andExpect { status { isOk() } }.andReturn().response.contentAsString,
        )

    private fun auditDetails(): List<String?> = jdbc.queryForList(
        "select coalesce(details::text, '') from audit.audit_event where tenant_id = ? and entity_type = 'conversation'",
        String::class.java, tenant.value,
    )

    @Test
    fun `a question is answered and a follow-up carries the earlier turns`() {
        // Arrange
        val id = create()

        // Act
        send(id, "O que é a NIS2 e a quem se aplica na prática?").andExpect {
            status { isOk() }
            jsonPath("$.topic") { value("O que é a NIS2 e a quem se aplica…") }
            jsonPath("$.status") { value("open") }
            jsonPath("$.mine") { value(true) }
            jsonPath("$.messages.length()") { value(2) }
            jsonPath("$.messages[1].role") { value("assistant") }
            jsonPath("$.messages[1].aiGenerated") { value(true) }
            jsonPath("$.messages[1].sources[0]") { value("NIS2 art. 21") }
        }
        ai.next = "Segunda [NIS2 art. 21]"
        send(id, "E para uma PME?").andExpect { status { isOk() } }

        // Assert
        assertThat(ai.asked).hasSize(2)
        assertThat(ai.asked[0].history).isEmpty()
        assertThat(ai.asked[1].question).isEqualTo("E para uma PME?")
        assertThat(ai.asked[1].history).containsExactly(
            AiTurn(AiTurnRole.USER, "O que é a NIS2 e a quem se aplica na prática?"),
            AiTurn(AiTurnRole.ASSISTANT, "Resposta [NIS2 art. 21]"),
        )
        val listed = list(rui, "analyst")
        assertThat(listed.get("consultantEmail").asString()).isEqualTo("marta@empresa.pt")
        assertThat(listed.get("conversations").get(0).get("messages").size()).isEqualTo(4)
    }

    @Test
    fun `a draft is held from the owner, shown to the consultant, and reviewed with an edit`() {
        // Arrange
        val id = create()
        ai.next = "Rascunho da política da IA"

        // Act: the owner asks for a draft
        send(id, "Faça um rascunho de política de passwords").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("awaiting_review") }
            jsonPath("$.messages[1].role") { value("notice") }
            jsonPath("$.messages[1].text") { value("A aguardar que a equipa de consultoria verifique e aprove.") }
            jsonPath("$.messages[1].sources.length()") { value(0) }
        }

        // Assert: the consultant sees the held text
        val held = list(marta, "consultant").get("conversations").single { it.get("id").asString() == id }
        assertThat(held.get("mine").asBoolean()).isFalse()
        assertThat(held.get("messages").get(1).get("text").asString()).isEqualTo("Rascunho da política da IA")
        assertThat(held.get("messages").get(1).get("heldForReview").asBoolean()).isTrue()
        assertThat(events.stream(ConversationSubmittedForReview::class.java).filter { it.conversationId.toString() == id }.count())
            .isEqualTo(1)

        // Act: the consultant edits and approves
        mvc.post("$CONVERSATIONS/$id/review") {
            header("Authorization", bearer("consultant", marta))
            header("X-Alinha-Tenant", tenant.value.toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"editedText":"Política revista","message":"Veja a secção 2."}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.status") { value("reviewed") }
        }

        // Assert: the owner reads the approved version, and the history now carries it
        val mine = list(rui, "analyst").get("conversations").single { it.get("id").asString() == id }.get("messages")
        assertThat(mine.get(1).get("role").asString()).isEqualTo("assistant")
        assertThat(mine.get(1).get("text").asString()).isEqualTo("Política revista")
        assertThat(mine.get(1).get("edited").asBoolean()).isTrue()
        assertThat(mine.get(2).get("role").asString()).isEqualTo("consultant")
        assertThat(events.stream(ConversationReviewed::class.java).filter { it.ownerSub == rui }.count()).isEqualTo(1)
        val original = jdbc.queryForObject(
            "select original_text from core.assistant_message where conversation_id = ? and role = 'assistant'", String::class.java,
            UUID.fromString(id),
        )
        assertThat(original).isEqualTo("Rascunho da política da IA")

        // A second review has nothing to approve
        mvc.post("$CONVERSATIONS/$id/review") {
            header("Authorization", bearer("consultant", marta))
            header("X-Alinha-Tenant", tenant.value.toString())
            contentType = MediaType.APPLICATION_JSON
            content = "{}"
        }.andExpect { status { isConflict() } }

        // What the owner asks after the review is theirs again: the consultant sees only up to the review. (The
        // first question after a draft request is a follow-up to it, held too; the second is not.)
        ai.next = "Resposta [NIS2 art. 21]"
        send(id, "Obrigado.").andExpect { jsonPath("$.status") { value("awaiting_review") } }
        review(id).andExpect { status { isOk() } }
        send(id, "O que é a NIS2?").andExpect { jsonPath("$.status") { value("reviewed") } }
        val afterReview = list(marta, "consultant").get("conversations").single { it.get("id").asString() == id }
        val shared = afterReview.get("messages")
        assertThat((0 until shared.size()).map { shared.get(it).get("text").asString() }).doesNotContain("O que é a NIS2?")
        assertThat(afterReview.get("messages").size()).isEqualTo(5)
    }

    @Test
    fun `a policy draft conversation can be created, and only a consultant reviews`() {
        mvc.post(CONVERSATIONS) {
            header("Authorization", bearer("analyst", rui))
            contentType = MediaType.APPLICATION_JSON
            content = """{"kind":"policy_draft"}"""
        }.andExpect {
            status { isCreated() }
            jsonPath("$.kind") { value("policy_draft") }
        }

        val id = create()
        send(id, "Escreve uma política de passwords").andExpect { jsonPath("$.status") { value("awaiting_review") } }
        mvc.post("$CONVERSATIONS/$id/review") {
            header("Authorization", bearer("responsible", rui))
            contentType = MediaType.APPLICATION_JSON
            content = "{}"
        }.andExpect { status { isForbidden() } }
    }

    @Test
    fun `after a review, the reviewer sees the newly held exchange but not the ordinary questions in between`() {
        // Arrange: a reviewed draft, then a follow-up (held) reviewed too
        val id = create()
        send(id, "Escreve uma política de passwords").andExpect { status { isOk() } }
        review(id).andExpect { status { isOk() } }
        send(id, "Obrigado.").andExpect { jsonPath("$.status") { value("awaiting_review") } }
        review(id).andExpect { status { isOk() } }

        // Act: an ordinary question (private), then a new draft request (held)
        ai.next = "Resposta privada [NIS2 art. 21]"
        send(id, "O que é a NIS2?").andExpect { jsonPath("$.status") { value("reviewed") } }
        ai.next = "Carta da IA"
        send(id, "Escreve uma carta à CNPD").andExpect { jsonPath("$.status") { value("awaiting_review") } }

        // Assert
        val texts = list(marta, "consultant").get("conversations").single { it.get("id").asString() == id }.get("messages")
            .let { m -> (0 until m.size()).map { m.get(it).get("text").asString() } }
        assertThat(texts).contains("Escreve uma política de passwords", "Escreve uma carta à CNPD", "Carta da IA")
        assertThat(texts).doesNotContain("O que é a NIS2?", "Resposta privada [NIS2 art. 21]")
        val owner = list(rui, "analyst").get("conversations").single { it.get("id").asString() == id }.get("messages")
        assertThat(owner.size()).isEqualTo(8)

        // After this review the window moves: the reviewer still never sees the private exchange.
        review(id).andExpect { status { isOk() } }
        val after = list(marta, "consultant").get("conversations").single { it.get("id").asString() == id }.get("messages")
            .let { m -> (0 until m.size()).map { m.get(it).get("text").asString() } }
        assertThat(after).contains("Carta da IA").doesNotContain("O que é a NIS2?")
    }

    @Test
    fun `while a draft waits for review, a later follow-up is held even after an ordinary question`() {
        val id = create()
        send(id, "Escreve uma política de passwords").andExpect { jsonPath("$.status") { value("awaiting_review") } }
        send(id, "Obrigado.").andExpect { jsonPath("$.messages[3].heldForReview") { value(true) } }

        send(id, "Agora em formato formal.").andExpect {
            jsonPath("$.status") { value("awaiting_review") }
            jsonPath("$.messages[5].heldForReview") { value(true) }
        }
    }

    @Test
    fun `another person in the organization cannot see or use someone else's conversation`() {
        val id = create()
        send(id, "O que é a NIS2?").andExpect { status { isOk() } }

        assertThat(list(ana, "responsible").get("conversations").size()).isZero()
        // Not sent for review: hidden from the consultant too
        assertThat(list(marta, "consultant").get("conversations").none { it.get("id").asString() == id }).isTrue()
        send(id, "Olá", sub = ana, role = "responsible").andExpect { status { isNotFound() } }
        mvc.patch("$CONVERSATIONS/$id") {
            header("Authorization", bearer("responsible", ana))
            contentType = MediaType.APPLICATION_JSON
            content = """{"topic":"Meu"}"""
        }.andExpect { status { isNotFound() } }
        mvc.delete("$CONVERSATIONS/$id") { header("Authorization", bearer("responsible", ana)) }
            .andExpect { status { isNotFound() } }
    }

    @Test
    fun `another organization's conversation does not exist`() {
        val other = TenantId(UUID.randomUUID())
        val id = create(tenantId = other)

        send(id, "O que é a NIS2?").andExpect { status { isNotFound() } }
        assertThat(list(rui, "analyst").get("conversations").none { it.get("id").asString() == id }).isTrue()
    }

    @Test
    fun `when the AI is unavailable nothing is stored, and a retry stores the question once`() {
        val id = create()
        ai.next = AiServiceUnavailableException(503, AiServiceUnavailableException.UNREACHABLE)

        send(id, "O que é a NIS2?").andExpect {
            status { isServiceUnavailable() }
            jsonPath("$.code") { value("AI_UNAVAILABLE") }
            jsonPath("$.detail") { value(org.hamcrest.Matchers.containsString("não foi enviada")) }
        }
        assertThat(list(rui, "analyst").get("conversations").single { it.get("id").asString() == id }.get("messages").size())
            .isZero()

        // The page sends the same question again once the AI is back.
        ai.next = "Resposta [NIS2 art. 21]"
        send(id, "O que é a NIS2?").andExpect {
            status { isOk() }
            jsonPath("$.messages.length()") { value(2) }
            jsonPath("$.messages[0].role") { value("user") }
            jsonPath("$.messages[1].role") { value("assistant") }
        }
        assertThat(ai.asked.last().history).isEmpty()
    }

    @Test
    fun `a question whose reply is held is left out of the history with it, so two questions never follow each other`() {
        val id = create()
        send(id, "O que é a NIS2?").andExpect { status { isOk() } }
        ai.next = "Carta à CNPD..."
        send(id, "Escreve uma carta à CNPD").andExpect { jsonPath("$.status") { value("awaiting_review") } }

        send(id, "E o RGPD?").andExpect { status { isOk() } }

        val history = ai.asked.last().history
        assertThat(history).containsExactly(
            AiTurn(AiTurnRole.USER, "O que é a NIS2?"),
            AiTurn(AiTurnRole.ASSISTANT, "Resposta [NIS2 art. 21]"),
        )
        assertThat(history.zipWithNext()).noneMatch { (a, b) -> a.role == AiTurnRole.USER && b.role == AiTurnRole.USER }
    }

    @Test
    fun `a reply longer than a message may hold is stored as not answered`() {
        val id = create()
        ai.next = "x".repeat(Conversations.MAX_MESSAGE_CHARS + 1)

        send(id, "O que é a NIS2?").andExpect {
            status { isOk() }
            jsonPath("$.messages[1].notAnswered") { value(true) }
            jsonPath("$.messages[1].text") { value(Conversations.NOT_ANSWERED_TEXT) }
        }
    }

    @Test
    fun `a consultant's own draft request is not held, a responsible person's is`() {
        val mine = create(sub = marta, role = "consultant")
        send(mine, "Escreve uma política de passwords", sub = marta, role = "consultant").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("open") }
            jsonPath("$.messages[1].role") { value("assistant") }
        }
        review(mine).andExpect { status { isForbidden() } }

        val theirs = create(sub = ana, role = "responsible")
        send(theirs, "Escreve uma política de passwords", sub = ana, role = "responsible").andExpect {
            jsonPath("$.status") { value("awaiting_review") }
            jsonPath("$.messages[1].role") { value("notice") }
        }
    }

    @Test
    fun `a held reply stored after a review sends it back for review, and is reviewed once more`() {
        val id = create()
        send(id, "Escreve uma política de passwords").andExpect { status { isOk() } }
        review(id).andExpect { status { isOk() } }
        review(id).andExpect { status { isConflict() } }
        assertThat(reviewedEvents(id)).isEqualTo(1)

        ai.next = "Segunda versão"
        send(id, "Escreve uma carta à CNPD").andExpect { jsonPath("$.status") { value("awaiting_review") } }

        // Waiting again: the consultant sees the newly held question and reply.
        val shared = list(marta, "consultant").get("conversations").single { it.get("id").asString() == id }.get("messages")
        assertThat((0 until shared.size()).map { shared.get(it).get("text").asString() })
            .contains("Escreve uma carta à CNPD", "Segunda versão")
        review(id).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("reviewed") }
        }
        assertThat(reviewedEvents(id)).isEqualTo(2)
    }

    @Test
    fun `a reply that fails the checks is the platform's not-answered text`() {
        val id = create()
        ai.next = AiDraftRejectedException(AiDraftRejection.NO_SOURCES, model = "model-x", promptVersion = "question.v4")

        send(id, "O que é a NIS2?").andExpect {
            status { isOk() }
            jsonPath("$.messages[1].notAnswered") { value(true) }
            jsonPath("$.messages[1].text") { value(Conversations.NOT_ANSWERED_TEXT) }
            jsonPath("$.messages[1].sources.length()") { value(0) }
        }

        // The refusal is in the trail (a run of them is a prompt-injection signal), with its reason and no text.
        val rejected = jdbc.queryForList(
            "select details::text from audit.audit_event where tenant_id = ? and entity_id = ? and action = 'ai.assistant-rejected'",
            String::class.java, tenant.value, id,
        )
        assertThat(rejected).singleElement().satisfies({ details ->
            assertThat(details).contains("no_sources").contains("question.v4").doesNotContain("NIS2")
        })
    }

    @Test
    fun `a send audits the answer with its provenance once, in the transaction that stores it`() {
        val id = create()

        send(id, "O que é a NIS2?").andExpect { status { isOk() } }

        val rows = jdbc.queryForList(
            "select action, ai_model, ai_prompt_version from audit.audit_event where tenant_id = ? and entity_id = ? and ai_model is not null",
            tenant.value, id,
        )
        assertThat(rows).singleElement().satisfies({ row ->
            assertThat(row["action"]).isEqualTo(Conversations.MESSAGE_ANSWERED)
            assertThat(row["ai_model"]).isEqualTo("model-x")
            assertThat(row["ai_prompt_version"]).isEqualTo("question.v2")
        })
    }

    @Test
    fun `a reply shaped like a document is held whatever the question said`() {
        val id = create()
        ai.next = "## Política de palavras-passe\n\n1. Objetivo [NIS2 art. 21]"

        send(id, "Como seria isto para nós?").andExpect {
            jsonPath("$.status") { value("awaiting_review") }
            jsonPath("$.messages[1].role") { value("notice") }
        }

        // A consultant's own conversation is never held, even for a document-shaped reply.
        val mine = create(sub = marta, role = "consultant")
        send(mine, "Como seria isto para nós?", sub = marta, role = "consultant").andExpect {
            jsonPath("$.status") { value("open") }
            jsonPath("$.messages[1].role") { value("assistant") }
        }
    }

    @Test
    fun `a consultant's edit of a held not-answered reply is an answer`() {
        val id = create()
        ai.next = AiDraftRejectedException(AiDraftRejection.NO_SOURCES)
        send(id, "Escreve uma carta à CNPD").andExpect { jsonPath("$.status") { value("awaiting_review") } }

        review(id, body = """{"editedText":"Carta revista pela consultora."}""").andExpect { status { isOk() } }

        val reply = list(rui, "analyst").get("conversations").single { it.get("id").asString() == id }.get("messages").get(1)
        assertThat(reply.get("text").asString()).isEqualTo("Carta revista pela consultora.")
        assertThat(reply.get("notAnswered").asBoolean()).isFalse()
        assertThat(reply.get("edited").asBoolean()).isTrue()
    }

    @Test
    fun `invalid input is 422 VALIDATION_FAILED`() {
        val id = create()
        listOf("", "   ", "?!", "a".repeat(1001)).forEach { text ->
            send(id, text).andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") { value("VALIDATION_FAILED") }
                jsonPath("$.errors[0].field") { value("text") }
            }
        }
        mvc.patch("$CONVERSATIONS/$id") {
            header("Authorization", bearer("analyst", rui))
            contentType = MediaType.APPLICATION_JSON
            content = """{"topic":"${"x".repeat(41)}"}"""
        }.andExpect { status { isUnprocessableContent() } }
        mvc.post(CONVERSATIONS) {
            header("Authorization", bearer("analyst", rui))
            contentType = MediaType.APPLICATION_JSON
            content = """{"kind":"poem"}"""
        }.andExpect { status { isUnprocessableContent() } }
        assertThat(ai.asked).isEmpty()
    }

    @Test
    fun `without the tool loop an answer is audited as text mode, one step and no tools`() {
        val id = create()

        send(id, "O que é a NIS2?").andExpect { status { isOk() } }

        val details = jdbc.queryForObject(
            "select details::text from audit.audit_event where tenant_id = ? and entity_id = ? and action = 'assistant.message-answered'",
            String::class.java, tenant.value, id,
        )
        val audited = json(details!!)
        assertThat(audited.get("mode").asString()).isEqualTo("text")
        assertThat(audited.get("steps").asInt()).isEqualTo(1)
        assertThat(audited.get("tools").size()).isZero()
    }

    @Test
    fun `rename and delete by the owner, audited without any text`() {
        val id = create()
        send(id, "Segredo pessoal sobre a NIS2").andExpect { status { isOk() } }

        mvc.patch("$CONVERSATIONS/$id") {
            header("Authorization", bearer("analyst", rui))
            contentType = MediaType.APPLICATION_JSON
            content = """{"topic":"Tópico privado"}"""
        }.andExpect {
            status { isOk() }
            jsonPath("$.topic") { value("Tópico privado") }
        }
        mvc.delete("$CONVERSATIONS/$id") { header("Authorization", bearer("analyst", rui)) }
            .andExpect { status { isNoContent() } }

        assertThat(list(rui, "analyst").get("conversations").size()).isZero()
        val details = auditDetails()
        assertThat(details).isNotEmpty()
        assertThat(details).noneMatch { it.orEmpty().let { d -> "Segredo" in d || "Resposta" in d || "privado" in d } }
        val actions = jdbc.queryForList(
            "select action from audit.audit_event where tenant_id = ? and entity_id = ?", String::class.java, tenant.value, id,
        )
        assertThat(actions).contains(
            "assistant.conversation-created", "assistant.message-sent", "assistant.message-answered",
            "assistant.conversation-renamed", "assistant.conversation-deleted",
        )
    }

    @Test
    fun `retention deletes conversations without activity for 180 days, in the current organization only`() {
        // Arrange
        val old = create()
        send(old, "O que é a NIS2?").andExpect { status { isOk() } }
        val recent = create()
        val other = TenantId(UUID.randomUUID())
        val otherOld = create(tenantId = other)
        jdbc.update(
            "update core.assistant_conversation set last_activity_at = now() - interval '181 days' where id in (?, ?)",
            UUID.fromString(old), UUID.fromString(otherOld),
        )

        // Act
        val deleted = asTenant(tenant) { retention.purgeCurrent() }

        // Assert
        assertThat(deleted).isEqualTo(1)
        assertThat(asTenant(tenant) { repository.findById(UUID.fromString(old)) == null }).isTrue()
        assertThat(asTenant(tenant) { repository.findById(UUID.fromString(recent)) != null }).isTrue()
        assertThat(asTenant(other) { repository.findById(UUID.fromString(otherOld)) != null }).isTrue()
        val messages = jdbc.queryForObject(
            "select count(*) from core.assistant_message where conversation_id = ?", Int::class.java, UUID.fromString(old),
        )
        assertThat(messages).isZero()
    }

    /** On another thread: MockMvc leaves its request bound to the test thread, and runAs refuses inside a request. */
    private fun <T : Any> asTenant(tenantId: TenantId, block: () -> T): T =
        try {
            CompletableFuture.supplyAsync { tenants.runAs(tenantId) { block() } }.join()
        } catch (e: CompletionException) {
            throw e.cause ?: e
        }
}

@SpringBootConfiguration
@EnableAutoConfiguration
@EntityScan(basePackages = ["pt.alinha.core.aigateway.internal.conversation", "pt.alinha.core.audit"])
@EnableJpaRepositories(basePackageClasses = [ConversationRepository::class, pt.alinha.core.audit.internal.AuditEventRepository::class])
@Import(
    SecurityConfig::class, AccessWebConfig::class, RequiresPermissionInterceptor::class,
    RolePermissionRegistry::class, PluginRegistry::class,
    TenantWebConfig::class, TenantResolutionInterceptor::class, JwtTenantContext::class, AssignedTenantReader::class,
    HibernateTenantResolver::class, CorrelationIdFilter::class, ScopedCorrelationContext::class, AuditActor::class, JpaAuditTrail::class,
    TenantJobRunner::class,
    Conversations::class, ConversationRetention::class, AssistantController::class, AssistantProblems::class,
    AssistantInsightsController::class, HandoffInbox::class, OrganizationNames::class, PolicyCatalogue::class,
    ReplySuggester::class, ReplySuggestionController::class, ConversationBriefingProvider::class,
    pt.alinha.core.audit.internal.JpaAuditHistory::class, pt.alinha.core.aigateway.internal.briefing.ChangesBriefingProvider::class,
    pt.alinha.core.aigateway.internal.briefing.BriefingService::class, pt.alinha.core.aigateway.internal.briefing.BriefingController::class,
    pt.alinha.core.aigateway.internal.briefing.BriefingContextProvider::class,
)
class AssistantWebTestApplication {
    /** `role.sub.tenant`: a consultant gets the `tenants` claim, anyone else `tenant_id`. */
    @Bean
    @Primary
    fun testJwtDecoder(): JwtDecoder = JwtDecoder { token ->
        val (role, sub, tenant) = (token.split(".") + listOf("", "")).take(3)
        val builder = Jwt.withTokenValue(token).header("alg", "none").subject(sub).claim("email_verified", true)
            .claim("email", "$sub@empresa.pt")
            .claim("realm_access", mapOf("roles" to listOf(role)))
        when {
            tenant.isEmpty() -> Unit
            role == "consultant" -> builder.claim("tenants", tenant.split("~"))
            else -> builder.claim("tenant_id", tenant)
        }
        builder.build()
    }

    @Bean
    fun stubAiGateway(audit: AuditTrail) = StubAiGateway(audit)

    /** The real catalogue: the conversation rebuilds a confirmed card from it. */
    @Bean
    fun assistantActions(permissions: Permissions) = AssistantActions(emptyList(), permissions)

    /** The organization plugin's context provider, as far as the inbox needs it: the name of the current organization. */
    @Bean
    fun organizationContext(): AssistantContextProvider = object : AssistantContextProvider {
        override val id = "organization"
        override val label = "Organização"
        override fun contextFor(caller: AssistantCaller) =
            AssistantContextSection(listOf(AssistantFact("Nome", "Empresa " + caller.tenant.value.toString().take(8))))
    }

    /** A plugin's briefing section, as far as the endpoint needs one. */
    @Bean
    fun riskAssetsBriefing(): pt.alinha.core.aigateway.AssistantBriefingProvider = object : pt.alinha.core.aigateway.AssistantBriefingProvider {
        override val id = "risk-assets"
        override val order = 30
        override fun briefingFor(caller: AssistantCaller) = pt.alinha.core.aigateway.BriefingSection(
            "risk-assets", "Riscos e ativos", pt.alinha.core.aigateway.BriefingStatus.ATTENTION,
            listOf(
                pt.alinha.core.aigateway.BriefingItem("Riscos altos", "3", "risks"),
                pt.alinha.core.aigateway.BriefingItem("Ativos", "12"),
            ),
            listOf(pt.alinha.core.aigateway.BriefingAction("Rever os riscos altos", "3 riscos altos", "risks", 30)),
        )
    }

    @Bean
    fun consultantContacts(): ConsultantContacts = object : ConsultantContacts {
        override fun consultantEmails() = mapOf("marta" to "marta@empresa.pt")
    }
}
