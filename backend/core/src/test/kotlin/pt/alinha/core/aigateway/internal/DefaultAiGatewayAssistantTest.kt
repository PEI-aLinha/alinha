package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.context.ApplicationEventPublisher
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AiDraftRejectedException
import pt.alinha.core.aigateway.AiDraftRejection
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AnswerKind
import pt.alinha.core.aigateway.AssistantActionKind
import pt.alinha.core.aigateway.HandoffReason
import pt.alinha.core.aigateway.HandoffSignal
import pt.alinha.core.audit.AiProvenance
import pt.alinha.core.audit.AuditTrail
import pt.alinha.core.aigateway.AssistantActionProvider
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/** ADR 0018 and 0019 through the gateway: what is offered, what comes back, and what the core keeps of it. */
class DefaultAiGatewayAssistantTest {
    private val json = JsonMapper.builder().build()
    private val stub = StubAiService()
    private val granted = mutableSetOf("asset:create", "dashboard:read", "risk:read")
    private val permissions = object : Permissions {
        override fun has(resource: String, action: String) = "$resource:$action" in granted
    }
    private val tenants = object : TenantContext {
        override fun current(): TenantId = TenantId(UUID.randomUUID())
        override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
        override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
    }
    private val updates = object : AssistantActionProvider {
        override fun actions() = listOf(UPDATE_ASSET)
    }
    private val actions = AssistantActions(listOf(updates), permissions)
    private val gateway = DefaultAiGateway(
        tenants,
        AiContextBuilder(tenants),
        QuestionContextBuilder(
            CatalogueRegistry("../../frameworks", ApplicationEventPublisher {}, TransactionOperations.withoutTransaction())
                .apply { onStartup() },
            noOrganizationContext(),
            assistantActions = actions,
        ),
        Redactor(),
        AiContractValidator(json),
        stub,
        AiOutputChecks(AiContractValidator(json), KnownSources(setOf(StubAiService.SOURCE))),
        NoAuditAssistant,
        AiRequestRepository(JdbcClient.create(DriverManagerDataSource())),
        AiServiceProperties(),
        actions,
    )

    private val asset = mapOf("name" to "Servidor", "type" to "server", "owner" to "Rui", "criticality" to "high")

    private fun answer(vararg extra: Pair<String, Any?>, sources: List<String> = emptyList(), text: String = "Boa prática: reveja os acessos.") =
        mapOf(
            "text" to text, "model" to "stub", "promptVersion" to "question.v5", "sources" to sources,
            "generatedAt" to StubAiService.GENERATED_AT, "aiGenerated" to true, "requiresHumanReview" to true,
        ) + extra

    private fun ask(flag: Boolean = true, page: String? = null) =
        gateway.ask(AiQuestionRequest("Como registo o servidor do escritório?", page = page, includeAssistantActions = flag))

    @Test
    fun `the actions the caller may use go out under assistant, not under untrusted, with the page`() {
        stub.response = { answer("answerKind" to "guidance") }

        ask(page = "assets")

        val context = stub.requests.single()["context"] as Map<*, *>
        val assistant = context["assistant"] as Map<*, *>
        assertThat(assistant["canHandoff"]).isEqualTo(true)
        assertThat(assistant["page"]).isEqualTo(mapOf("route" to "assets"))
        assertThat((assistant["actions"] as List<*>).map { (it as Map<*, *>)["id"] }).containsExactly("open-page", "create-asset")
        assertThat((context["untrusted"] as Map<*, *>).keys).doesNotContain("assistant")
    }

    @Test
    fun `redaction keeps the catalogue's param names, so the AI can fill them in`() {
        stub.response = { answer("answerKind" to "guidance") }

        ask()

        val assistant = (stub.requests.single()["context"] as Map<*, *>)["assistant"] as Map<*, *>
        val createAsset = (assistant["actions"] as List<*>).map { it as Map<*, *> }.single { it["id"] == "create-asset" }
        assertThat((createAsset["params"] as List<*>).map { (it as Map<*, *>)["name"] })
            .containsExactly("name", "type", "owner", "criticality", "description")
    }

    @Test
    fun `without the flag nothing is offered, and a proposal that comes back anyway is dropped`() {
        stub.response = { answer("answerKind" to "guidance", "proposedActions" to listOf(mapOf("actionId" to "create-asset", "params" to asset))) }

        val draft = ask(flag = false)

        assertThat((stub.requests.single()["context"] as Map<*, *>).keys).containsExactly("untrusted", "page")
        assertThat(draft.proposedActions).isEmpty()
    }

    @Test
    fun `without tools an operation on an existing record is neither offered nor accepted`() {
        granted += "asset:edit"
        val proposal = mapOf("actionId" to "update-asset", "params" to mapOf("assetId" to "SRV01", "criticality" to "low"))
        stub.response = { answer("answerKind" to "guidance", "proposedActions" to listOf(proposal)) }

        val draft = ask()

        val assistant = (stub.requests.single()["context"] as Map<*, *>)["assistant"] as Map<*, *>
        assertThat((assistant["actions"] as List<*>).map { (it as Map<*, *>)["id"] }).doesNotContain("update-asset")
        assertThat(draft.proposedActions).isEmpty()
    }

    @Test
    fun `a bad page is refused before anything leaves the core`() {
        assertThrows<IllegalArgumentException> { AiQuestionRequest("pergunta", page = "assets?x=<script>") }
        assertThrows<IllegalArgumentException> { AiQuestionRequest("pergunta", page = "a".repeat(201)) }
        AiQuestionRequest("pergunta", page = "assessment/results")
        AiQuestionRequest("pergunta", page = "")
    }

    @Test
    fun `proposals are validated again, the AI's unknown ids, params and personal values never get through`() {
        stub.response = {
            answer(
                "answerKind" to "guidance",
                "proposedActions" to listOf(
                    mapOf("actionId" to "create-asset", "params" to asset + ("admin" to true)),
                    mapOf("actionId" to "create-risk", "params" to mapOf("threat" to "x", "likelihood" to 1, "impact" to 1)),
                    mapOf("actionId" to "invite-analyst", "params" to mapOf("email" to "x@y.pt")),
                ),
            )
        }

        val draft = ask()

        // create-risk needs risk:edit and invite-analyst member:manage: neither was offered to this caller.
        val card = draft.proposedActions.single()
        assertThat(card.actionId).isEqualTo("create-asset")
        assertThat(card.kind).isEqualTo(AssistantActionKind.WRITE)
        assertThat(card.params).isEqualTo(asset)
        assertThat(draft.answerKind).isEqualTo(AnswerKind.GUIDANCE)
    }

    @Test
    fun `an uncited guidance or conversation answer is accepted and keeps its kind`() {
        stub.response = { answer("answerKind" to "guidance") }
        assertThat(ask().answerKind).isEqualTo(AnswerKind.GUIDANCE)

        stub.response = { answer("answerKind" to "conversation", text = "Olá! Em que posso ajudar?") }
        assertThat(ask().answerKind).isEqualTo(AnswerKind.CONVERSATION)
    }

    @Test
    fun `an uncited answer that is not guidance or conversation is still refused`() {
        stub.response = { answer("answerKind" to "legal") }
        assertThat(assertThrows<AiDraftRejectedException> { ask() }.reason).isEqualTo(AiDraftRejection.NO_SOURCES)

        stub.response = { answer() }
        assertThat(assertThrows<AiDraftRejectedException> { ask() }.reason).isEqualTo(AiDraftRejection.NO_SOURCES)
    }

    @Test
    fun `guidance that speaks of the law without citing it is refused`() {
        stub.response = { answer("answerKind" to "guidance", text = "Segundo o artigo 21.º tem de notificar em 24 horas.") }

        assertThat(assertThrows<AiDraftRejectedException> { ask() }.reason).isEqualTo(AiDraftRejection.LEGAL_CLAIM_NOT_CITED)
    }

    @Test
    fun `a cited answer is legal whatever the service says, and invented citations stay refused`() {
        stub.response = { answer("answerKind" to "guidance", sources = listOf(StubAiService.SOURCE), text = "Sim [${StubAiService.SOURCE}].") }
        assertThat(ask().answerKind).isEqualTo(AnswerKind.LEGAL)

        stub.response = { answer("answerKind" to "guidance", text = "Veja [Lei 99/2099].") }
        assertThat(assertThrows<AiDraftRejectedException> { ask() }.reason).isEqualTo(AiDraftRejection.CITATION_NOT_A_SOURCE)
    }

    @Test
    fun `the handoff signal is read, and unknown fields are ignored`() {
        stub.response = {
            answer(
                "answerKind" to "guidance", "handoff" to mapOf("suggested" to true, "reason" to "sensitive_topic"),
                "somethingNew" to mapOf("a" to 1),
            )
        }

        assertThat(ask().handoff).isEqualTo(HandoffSignal(true, HandoffReason.SENSITIVE_TOPIC))
    }

    @Test
    fun `a not-answered reply keeps the handoff signal and has no kind`() {
        stub.response = {
            answer("notAnswered" to true, "handoff" to mapOf("suggested" to true, "reason" to "out_of_scope"))
        }

        val draft = ask()

        assertThat(draft.notAnswered).isTrue()
        assertThat(draft.answerKind).isNull()
        assertThat(draft.handoff).isEqualTo(HandoffSignal(true, HandoffReason.OUT_OF_SCOPE))
    }

    @Test
    fun `an old service answer without the new fields still works`() {
        stub.response = { StubAiService.validDraft() + mapOf("text" to "Resposta [${StubAiService.SOURCE}].") }

        val draft = ask()

        assertThat(draft.answerKind).isEqualTo(AnswerKind.LEGAL)
        assertThat(draft.proposedActions).isEmpty()
        assertThat(draft.handoff).isNull()
    }

    @Test
    fun `an answer with more than three proposals or a bad kind or reason breaks the contract`() {
        val four = List(4) { mapOf("actionId" to "open-page", "params" to mapOf("page" to "dashboard")) }
        listOf(
            answer("answerKind" to "guidance", "proposedActions" to four),
            answer("answerKind" to "poetry"),
            answer("answerKind" to "guidance", "handoff" to mapOf("suggested" to true, "reason" to "boredom")),
        ).forEach { body ->
            stub.response = { body }
            assertThat(assertThrows<AiDraftRejectedException> { ask() }.reason).isEqualTo(AiDraftRejection.INVALID_FORMAT)
        }
    }
}

private object NoAuditAssistant : AuditTrail {
    override fun record(action: String, entityType: String, entityId: String, details: Map<String, Any?>, provenance: AiProvenance?) =
        error("ask() must not write to the audit trail")
}
