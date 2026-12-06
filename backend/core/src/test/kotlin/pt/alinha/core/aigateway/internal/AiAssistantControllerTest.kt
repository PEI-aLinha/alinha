package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import jakarta.servlet.ServletException
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.security.oauth2.server.resource.autoconfigure.OAuth2ResourceServerProperties
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import pt.alinha.core.access.internal.AccessWebConfig
import pt.alinha.core.access.internal.RequiresPermissionInterceptor
import pt.alinha.core.access.internal.RolePermissionRegistry
import pt.alinha.core.access.internal.SecurityConfig
import pt.alinha.core.aigateway.AiDraft
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiGateway
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AiRequest
import pt.alinha.core.aigateway.AiServiceUnavailableException
import pt.alinha.core.aigateway.AiTask
import pt.alinha.core.aigateway.UnknownControlException
import pt.alinha.core.audit.AiProvenance
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.registry.PluginRegistry
import pt.alinha.core.tenant.ConsultantContacts
import pt.alinha.core.tenant.internal.ASSIGNED_TENANTS_CLAIM
import pt.alinha.core.tenant.internal.JwtTenantContext
import pt.alinha.core.tenant.internal.TENANT_CLAIM
import pt.alinha.core.tenant.internal.TenantResolutionInterceptor
import pt.alinha.core.tenant.internal.TenantWebConfig
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

private const val PATH = "/api/ai/assistant/ask"
private const val CONSULTANT = "consultor@exemplo.pt"
private const val SOURCE = "Decreto-Lei n.º 125/2025, artigo 27.º"
private const val ANSWER = "Adote as medidas técnicas e organizativas [$SOURCE]."
private val ORG = UUID.fromString("00000000-0000-0000-0000-00000000000a")

/**
 * `POST /api/ai/assistant/ask` (FR21): permission `assistant:ask`, a bounded question, a labelled answer with its
 * sources, "ask the consultant" when the legislation does not cover it, and one audit event with the provenance only.
 */
@SpringBootTest(
    classes = [AssistantWebTestApplication::class],
    properties = [
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=https://keycloak.test/realms/alinha",
        "spring.security.oauth2.resourceserver.jwt.audiences=alinha-api",
        "alinha.assistant.consultant-email=$CONSULTANT",
        "spring.autoconfigure.exclude=" +
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
    ],
)
@AutoConfigureMockMvc
class AiAssistantControllerTest {
    @Autowired private lateinit var mockMvc: MockMvc
    @Autowired private lateinit var gateway: RecordingAiGateway
    @Autowired private lateinit var audit: RecordingAudit
    @Autowired private lateinit var contacts: FakeConsultantContacts

    @BeforeEach
    fun reset() {
        gateway.questions.clear()
        gateway.answer = { RecordingAiGateway.answered() }
        audit.records.clear()
        audit.failure = null
        contacts.emails = emptyMap()
        contacts.failure = null
    }

    private fun questionJson(
        question: String,
        framework: String? = null,
        controlId: String? = null,
        catalogueVersion: Int? = null,
    ): String =
        JsonMapper.builder().build().writeValueAsString(
            buildMap {
                put("question", question)
                framework?.let { put("framework", it) }
                controlId?.let { put("controlId", it) }
                catalogueVersion?.let { put("catalogueVersion", it) }
            },
        )

    private fun ask(question: String, role: String = "analyst", framework: String? = null, controlId: String? = null) =
        mockMvc.post(PATH) {
            header("Authorization", "Bearer $role")
            contentType = MediaType.APPLICATION_JSON
            content = questionJson(question, framework, controlId)
        }

    @Test
    fun `a question is answered with its sources and the AI label`() {
        ask("Que medidas técnicas tenho de tomar?").andExpect {
            status { isOk() }
            jsonPath("$.text") { value(ANSWER) }
            jsonPath("$.sources[0]") { value(SOURCE) }
            jsonPath("$.notAnswered") { value(false) }
            jsonPath("$.aiGenerated") { value(true) }
            jsonPath("$.generatedAt") { exists() }
        }
        assertThat(gateway.questions.single().question).isEqualTo("Que medidas técnicas tenho de tomar?")
    }

    @Test
    fun `a not answered question returns the consultant email`() {
        gateway.answer = { notAnswered() }

        ask("Qual é o prazo de notificação de incidentes?").andExpect {
            status { isOk() }
            jsonPath("$.notAnswered") { value(true) }
            jsonPath("$.sources") { isEmpty() }
            jsonPath("$.consultantEmail") { value(CONSULTANT) }
        }
    }

    @Test
    fun `a not answered answer never carries the service's sources`() {
        // Defense in depth: even if the gateway hands back sources with notAnswered, the client sees none.
        gateway.answer = { notAnswered().copy(sources = listOf(SOURCE)) }

        ask("Qual é o prazo de notificação de incidentes?").andExpect {
            status { isOk() }
            jsonPath("$.notAnswered") { value(true) }
            jsonPath("$.sources") { isEmpty() }
        }
    }

    @Test
    fun `the organization's own consultant is offered, not the platform address`() {
        // Multi-tenant: "your consultant" is a different person per organization; #275 reads them per tenant.
        contacts.emails = mapOf("sub-1" to "ana@consultoria.pt", "sub-2" to "rui@consultoria.pt")
        gateway.answer = { notAnswered() }

        ask("Qual é o prazo de notificação de incidentes?").andExpect {
            status { isOk() }
            jsonPath("$.consultantEmail") { value("ana@consultoria.pt") }
        }
    }

    @Test
    fun `the platform address is the fallback when the identity provider cannot be read`() {
        // The address is a hint: an answer must not fail because the directory is down.
        contacts.failure = IllegalStateException("keycloak down")

        ask("Que medidas técnicas tenho de tomar?").andExpect {
            status { isOk() }
            jsonPath("$.consultantEmail") { value(CONSULTANT) }
        }
    }

    @Test
    fun `the platform's own text is sent when the service says it does not know`() {
        // The service is a separate process: its text is not trusted, only its flag and the absence of sources.
        gateway.answer = { notAnswered().copy(text = "Uma resposta que o serviço inventou.") }

        ask("Qual é o prazo de notificação de incidentes?").andExpect {
            status { isOk() }
            jsonPath("$.notAnswered") { value(true) }
            jsonPath("$.text") {
                value("Não tenho essa informação na legislação de referência da plataforma. Pergunte à equipa de consultoria.")
            }
        }
    }

    @Test
    fun `a blank question is a 422`() {
        ask("   ").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("VALIDATION_FAILED") }
        }
        assertThat(gateway.questions).isEmpty()
    }

    @Test
    fun `a question over 1000 characters is a 422`() {
        ask("a".repeat(1001)).andExpect { status { isUnprocessableContent() } }
        assertThat(gateway.questions).isEmpty()
    }

    @Test
    fun `a question without letters is a 422 like a blank one`() {
        for (question in listOf("?!", "😀😀", "123 456")) {
            ask(question).andExpect {
                status { isUnprocessableContent() }
                jsonPath("$.code") { value("VALIDATION_FAILED") }
            }
        }
        assertThat(gateway.questions).isEmpty()
    }

    @Test
    fun `1000 characters are accepted and sent trimmed`() {
        ask(" " + "a".repeat(1000) + " ").andExpect { status { isOk() } }

        assertThat(gateway.questions.single().question).hasSize(1000)
    }

    @Test
    fun `the page's catalogue version reaches the gateway`() {
        mockMvc.post(PATH) {
            header("Authorization", "Bearer analyst")
            contentType = MediaType.APPLICATION_JSON
            content = questionJson("E neste controlo?", "nis2-qnrcs", "GR.CO-3-B", catalogueVersion = 3)
        }.andExpect { status { isOk() } }

        val question = gateway.questions.single()
        assertThat(question.framework).isEqualTo("nis2-qnrcs")
        assertThat(question.controlId).isEqualTo("GR.CO-3-B")
        assertThat(question.catalogueVersion).isEqualTo(3)
    }

    @Test
    fun `an unknown control is a 422 with code UNKNOWN_CONTROL`() {
        gateway.answer = { throw UnknownControlException("nis2-qnrcs", "XX-9") }

        ask("E este controlo?", framework = "nis2-qnrcs", controlId = "XX-9").andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("UNKNOWN_CONTROL") }
        }
        assertThat(audit.records).isEmpty()
    }

    @Test
    fun `the AI Service being down is a 503 with a Portuguese message and no audit event`() {
        gateway.answer = { throw AiServiceUnavailableException(null, "unreachable") }

        ask("Que medidas técnicas tenho de tomar?").andExpect {
            status { isServiceUnavailable() }
            jsonPath("$.code") { value("ASSISTANT_UNAVAILABLE") }
            jsonPath("$.detail") { value("O assistente não está disponível de momento. Tente mais tarde ou fale com a equipa de consultoria.") }
        }
        assertThat(audit.records).isEmpty()
    }

    @Test
    fun `a request the gateway refuses to build is a 503, not a raw 500`() {
        // The context exceeded the AI Service's size limit: nothing useful for the person, and no audit event.
        gateway.answer = { throw InvalidAiRequestException("AI request is 300000 bytes, over the AI Service's limit") }

        ask("Que medidas técnicas tenho de tomar?").andExpect {
            status { isServiceUnavailable() }
            jsonPath("$.code") { value("ASSISTANT_UNAVAILABLE") }
        }
        assertThat(audit.records).isEmpty()
    }

    @Test
    fun `an audit failure after a successful answer is not turned into a 503`() {
        // The catch around the gateway call must not swallow every IllegalArgumentException in the controller: a
        // broken provenance write is a real failure (RNF04). MockMvc rethrows it; a real container answers 500.
        audit.failure = IllegalArgumentException("the audit write broke")

        assertThatThrownBy { ask("Que medidas técnicas tenho de tomar?") }
            .isInstanceOf(ServletException::class.java)
            .hasRootCauseInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a rejected answer is the not answered answer, not an outage`() {
        // An uncited or unsourced answer is FR21's "not in the reference legislation": tell the user, do not tell
        // them to try again later.
        gateway.answer = {
            throw AiDraftRejectedException(AiDraftRejection.NO_SOURCES, "fake/eu-model-1", "question.v1")
        }

        ask("Que medidas técnicas tenho de tomar?").andExpect {
            status { isOk() }
            jsonPath("$.notAnswered") { value(true) }
            jsonPath("$.sources") { isEmpty() }
            jsonPath("$.text") {
                value("Não tenho essa informação na legislação de referência da plataforma. Pergunte à equipa de consultoria.")
            }
            jsonPath("$.consultantEmail") { value(CONSULTANT) }
        }
        // Nothing AI-generated reached the client, so there is no provenance; the refusal is still on record.
        val record = audit.records.single()
        assertThat(record.action).isEqualTo("ai.assistant-rejected")
        assertThat(record.entityType).isEqualTo("assistant")
        assertThat(record.details["reason"]).isEqualTo("no_sources")
        assertThat(record.details["model"]).isEqualTo("fake/eu-model-1")
        assertThat(record.details["promptVersion"]).isEqualTo("question.v1")
        assertThat(record.provenance).isNull()
        assertThat(record.details.values.map { it.toString() }).noneMatch { "Que medidas" in it }
    }

    @Test
    fun `a rejection keeps only reference-shaped model and prompt values`() {
        // Nothing in a rejected body passed the contract: whatever it names must not reach the INSERT-only audit table
        // or the log unbounded.
        gateway.answer = {
            throw AiDraftRejectedException(AiDraftRejection.INVALID_FORMAT, "x".repeat(300) + "\nDROP", "<script>")
        }

        ask("Que medidas técnicas tenho de tomar?").andExpect { status { isOk() } }

        val record = audit.records.single()
        assertThat(record.details["model"]).isNull()
        assertThat(record.details["promptVersion"]).isNull()
    }

    @Test
    fun `a catalogue version without a framework is a 422`() {
        mockMvc.post(PATH) {
            header("Authorization", "Bearer analyst")
            contentType = MediaType.APPLICATION_JSON
            content = questionJson("E neste controlo?", catalogueVersion = 3)
        }.andExpect {
            status { isUnprocessableContent() }
            jsonPath("$.code") { value("INVALID_PAGE_CONTEXT") }
        }
        assertThat(gateway.questions).isEmpty()
    }

    @Test
    fun `an analyst may ask`() {
        ask("Que medidas técnicas tenho de tomar?", role = "analyst").andExpect { status { isOk() } }
    }

    @Test
    fun `a registrant is a 403`() {
        ask("Que medidas técnicas tenho de tomar?", role = "registrant").andExpect { status { isForbidden() } }
        assertThat(gateway.questions).isEmpty()
    }

    @Test
    fun `no token is a 401`() {
        mockMvc.post(PATH) {
            contentType = MediaType.APPLICATION_JSON
            content = questionJson("Que medidas técnicas tenho de tomar?")
        }.andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `the audit event carries the model, prompt version and sources, never the question`() {
        val question = "Sou a Ana Silva. Que medidas técnicas tenho de tomar?"

        ask(question).andExpect { status { isOk() } }

        val record = audit.records.single()
        assertThat(record.action).isEqualTo("ai.assistant-answered")
        assertThat(record.entityType).isEqualTo("assistant")
        assertThat(UUID.fromString(record.entityId)).isNotNull()
        assertThat(record.details.keys).containsExactlyInAnyOrder("model", "promptVersion", "sources", "notAnswered")
        assertThat(record.details["model"]).isEqualTo("fake/eu-model-1")
        assertThat(record.details["promptVersion"]).isEqualTo("question.v1")
        assertThat(record.details["sources"]).isEqualTo(listOf(SOURCE))
        assertThat(record.details["notAnswered"]).isEqualTo(false)
        assertThat(record.details.values.map { it.toString() }).noneMatch { "Ana Silva" in it }
        assertThat(record.provenance!!.model).isEqualTo("fake/eu-model-1")
    }

    private fun notAnswered() = AiDraft(
        text = "Não tenho essa informação na legislação de referência da plataforma. Pergunte à equipa de consultoria.",
        model = "fake/eu-model-1",
        promptVersion = "question.v1",
        sources = emptyList(),
        generatedAt = Instant.parse("2026-12-02T10:00:00Z"),
        notAnswered = true,
    )
}

/** The gateway, with a canned answer or the exception a test wants. Records the questions it was asked. */
class RecordingAiGateway : AiGateway {
    val questions = mutableListOf<AiQuestionRequest>()

    var answer: (AiQuestionRequest) -> AiDraft = { answered() }

    override fun ask(request: AiQuestionRequest): AiDraft {
        questions += request
        return answer(request)
    }

    override fun draft(request: AiRequest): AiDraft = error("the assistant never drafts")

    override fun requestDraft(request: AiRequest, requestedBy: String, entityType: String, entityId: String): UUID =
        error("the assistant never queues drafts")

    override fun recordProvenance(draft: AiDraft, task: AiTask, entityType: String, entityId: String) =
        error("the assistant records its own audit event")

    companion object {
        fun answered() = AiDraft(
            text = ANSWER,
            model = "fake/eu-model-1",
            promptVersion = "question.v1",
            sources = listOf(SOURCE),
            generatedAt = Instant.parse("2026-12-02T10:00:00Z"),
        )
    }
}

data class Recorded(
    val action: String,
    val entityType: String,
    val entityId: String,
    val details: Map<String, Any?>,
    val provenance: AiProvenance?,
)

/** Fails the request if the controller records outside a transaction (AuditTrail: RNF04). */
class RecordingAudit : AuditTrail {
    val records = mutableListOf<Recorded>()

    /** An audit write that fails after the answer was already generated: it must not look like an outage. */
    var failure: RuntimeException? = null

    override fun record(action: String, entityType: String, entityId: String, details: Map<String, Any?>, provenance: AiProvenance?) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) { "the audit event needs a transaction" }
        failure?.let { throw it }
        records += Recorded(action, entityType, entityId, details, provenance)
    }
}

/** The tenant's consultants, as the identity provider would give them; a failure to read it is a test too. */
class FakeConsultantContacts : ConsultantContacts {
    var emails: Map<String, String> = emptyMap()
    var failure: RuntimeException? = null

    override fun consultantEmails(): Map<String, String> {
        failure?.let { throw it }
        return emails
    }
}

@SpringBootConfiguration
@EnableAutoConfiguration
@Import(
    SecurityConfig::class,
    AccessWebConfig::class,
    RequiresPermissionInterceptor::class,
    RolePermissionRegistry::class,
    PluginRegistry::class,
    TenantWebConfig::class,
    TenantResolutionInterceptor::class,
    JwtTenantContext::class,
    AiAssistantController::class,
)
class AssistantWebTestApplication {
    /** The token value names the role; every role belongs to ORG (or, for a consultant, is assigned to it). */
    @Bean
    @Primary
    fun testJwtDecoder(): JwtDecoder = JwtDecoder { token ->
        val builder = Jwt.withTokenValue(token)
            .header("alg", "none")
            .subject("user-1")
            .claim("realm_access", mapOf("roles" to listOf(token)))
        if (token == "consultant") {
            builder.claim(ASSIGNED_TENANTS_CLAIM, listOf(ORG.toString()))
        } else {
            builder.claim(TENANT_CLAIM, ORG.toString())
        }
        builder.build()
    }

    @Bean
    fun aiGateway(): RecordingAiGateway = RecordingAiGateway()

    @Bean
    fun auditTrail(): RecordingAudit = RecordingAudit()

    @Bean
    fun consultantContacts(): FakeConsultantContacts = FakeConsultantContacts()

    /** Real begin/commit life cycle, without a database: the controller must record its audit event inside one. */
    @Bean
    fun transactionManager(): PlatformTransactionManager = NoDatabaseTransactionManager()

    @Bean
    fun transactions(transactionManager: PlatformTransactionManager) = TransactionTemplate(transactionManager)
}

class NoDatabaseTransactionManager : AbstractPlatformTransactionManager() {
    override fun doGetTransaction(): Any = Any()
    override fun doBegin(transaction: Any, definition: TransactionDefinition) = Unit
    override fun doCommit(status: DefaultTransactionStatus) = Unit
    override fun doRollback(status: DefaultTransactionStatus) = Unit
}
