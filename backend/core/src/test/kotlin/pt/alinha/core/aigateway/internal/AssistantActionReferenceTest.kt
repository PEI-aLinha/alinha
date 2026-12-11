package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantActionKind
import pt.alinha.core.aigateway.AssistantActionProvider
import pt.alinha.core.aigateway.AssistantActionSpec
import pt.alinha.core.aigateway.AssistantEntity
import pt.alinha.core.aigateway.AssistantParamSpec
import pt.alinha.core.aigateway.AssistantParamType
import pt.alinha.core.aigateway.AssistantPermissionSpec
import pt.alinha.core.aigateway.AssistantRequestSpec
import pt.alinha.core.aigateway.ProposedAction
import pt.alinha.core.aigateway.ProposedActionState
import pt.alinha.core.aigateway.internal.conversation.Message
import pt.alinha.core.aigateway.internal.conversation.MessageRole
import pt.alinha.core.aigateway.internal.conversation.ProposedActionView
import pt.alinha.core.aigateway.internal.conversation.StoredActions
import java.time.Instant
import java.util.UUID

/** An update of an existing record, as a plugin declares it. */
internal val UPDATE_ASSET = AssistantActionSpec(
    id = "update-asset",
    kind = AssistantActionKind.WRITE,
    label = "Alterar um ativo",
    description = "Changes an asset.",
    permission = AssistantPermissionSpec("asset", "edit"),
    request = AssistantRequestSpec("PATCH", "/risk-assets/assets/{assetId}"),
    params = listOf(
        AssistantParamSpec("assetId", AssistantParamType.STRING, required = true, label = "Ativo", entity = "asset"),
        AssistantParamSpec(
            "criticality", AssistantParamType.ENUM, label = "Criticidade", values = listOf("low", "high"),
            valueLabels = mapOf("low" to "Baixa", "high" to "Alta"),
        ),
        AssistantParamSpec("description", AssistantParamType.STRING, label = "Descrição", maxLength = 100),
    ),
    summary = "Alterar o ativo «{assetId}».",
)

private const val SRV01 = "7d1c0c8e-1111-4a43-9f55-0d4f6f1b2c11"
private const val SRV02 = "7d1c0c8e-2222-4a43-9f55-0d4f6f1b2c22"

private fun conversationMessage(actions: List<ProposedAction>) = Message(
    UUID.randomUUID(), UUID.randomUUID(), MessageRole.ASSISTANT, null, "Posso propor.", createdAt = Instant.EPOCH, actions = actions,
)

/** ADR 0023, amendment: the AI never decides which record a proposal changes. */
class AssistantActionReferenceTest {
    private val permissions = object : Permissions {
        override fun has(resource: String, action: String) = true
    }

    private fun actions(vararg specs: AssistantActionSpec = arrayOf(UPDATE_ASSET)) = AssistantActions(
        listOf(object : AssistantActionProvider { override fun actions() = specs.toList() }), permissions,
    )

    private val found = listOf(AssistantEntity("asset", SRV01, "SRV01"), AssistantEntity("asset", SRV02, "SRV02"))

    private fun proposal(vararg params: Pair<String, Any?>) = mapOf("actionId" to "update-asset", "params" to mapOf(*params))

    private fun cards(vararg proposals: Map<String, Any?>, entities: List<AssistantEntity> = found) =
        actions().validate(proposals.toList(), listOf("update-asset"), entities)

    @Test
    fun `an id a tool returned becomes a card that names the record and sends only what changes`() {
        val card = cards(proposal("assetId" to SRV01, "criticality" to "low")).single()

        assertThat(card.summary).isEqualTo("Alterar o ativo «SRV01».")
        assertThat(card.details.map { it.label to it.value }).containsExactly("Ativo" to "SRV01", "Criticidade" to "Baixa")
        assertThat(card.request!!.method).isEqualTo("PATCH")
        assertThat(card.request!!.path).isEqualTo("/risk-assets/assets/$SRV01")
        assertThat(card.request!!.body).isEqualTo(mapOf("criticality" to "low"))
        assertThat(card.fields.map { it.name }).containsExactly("criticality", "description")
    }

    @Test
    fun `the exact name of a record a tool returned is replaced by its id`() {
        val card = cards(proposal("assetId" to " SRV02 ", "criticality" to "low")).single()

        assertThat(card.params["assetId"]).isEqualTo(SRV02)
        assertThat(card.request!!.path).isEqualTo("/risk-assets/assets/$SRV02")
        assertThat(card.summary).isEqualTo("Alterar o ativo «SRV02».")
    }

    @Test
    fun `a record no tool returned, of another type or with a shared name drops the proposal`() {
        val change = arrayOf("criticality" to "low")

        assertThat(cards(proposal("assetId" to SRV01, *change), entities = emptyList())).isEmpty()
        assertThat(cards(proposal("assetId" to "7d1c0c8e-3333-4a43-9f55-0d4f6f1b2c33", *change))).isEmpty()
        assertThat(cards(proposal("assetId" to "SRV", *change))).isEmpty()
        assertThat(cards(proposal("assetId" to "srv01", *change))).isEmpty()
        assertThat(cards(proposal(*change))).isEmpty()
        assertThat(cards(proposal("assetId" to 1, *change))).isEmpty()
        assertThat(cards(proposal("assetId" to SRV01, *change), entities = listOf(AssistantEntity("critical-service", SRV01, "SRV01"))))
            .isEmpty()
        val twins = listOf(AssistantEntity("asset", SRV01, "SRV"), AssistantEntity("asset", SRV02, "SRV"))
        assertThat(cards(proposal("assetId" to "SRV", *change), entities = twins)).isEmpty()
        // The same record seen by two tools is still one.
        assertThat(cards(proposal("assetId" to "SRV01", *change), entities = found + found)).hasSize(1)
    }

    @Test
    fun `an update with nothing to change is dropped`() {
        assertThat(cards(proposal("assetId" to SRV01))).isEmpty()
        assertThat(cards(proposal("assetId" to SRV01, "criticality" to "urgent", "description" to "  "))).isEmpty()
    }

    @Test
    fun `two proposals about the same record are one card, about different records two`() {
        val cards = cards(
            proposal("assetId" to SRV01, "criticality" to "low"),
            proposal("assetId" to "SRV01", "description" to "Antigo"),
            proposal("assetId" to SRV02, "criticality" to "low"),
        )

        assertThat(cards.map { it.params["assetId"] }).containsExactly(SRV01, SRV02)
    }

    @Test
    fun `an operation on an existing record is offered only when tools can run`() {
        val sut = actions()

        assertThat(sut.contextActions().map { it["id"] }).doesNotContain("update-asset").contains("create-asset")
        val offered = sut.contextActions(withReferences = true).single { it["id"] == "update-asset" }
        val params = (offered["params"] as List<*>).map { it as Map<*, *> }
        // The person never types an id, and the AI Service learns nothing new about the param.
        assertThat(params.single { it["name"] == "assetId" }.keys).doesNotContain("fillable", "entity")
        assertThat(params.single { it["name"] == "criticality" }["fillable"]).isEqualTo(true)
    }

    @Test
    fun `the confirmed card keeps the record's name and forgets what the person cleared`() {
        val sut = actions()
        val card = cards(proposal("assetId" to SRV01, "criticality" to "high", "description" to "Antigo")).single()

        val amended = sut.amend(card, mapOf("criticality" to "low", "assetId" to SRV02))

        assertThat(amended.params).isEqualTo(mapOf("assetId" to SRV01, "criticality" to "low"))
        assertThat(amended.summary).isEqualTo("Alterar o ativo «SRV01».")
        assertThat(amended.details.map { it.value }).containsExactly("SRV01", "Baixa")
    }

    @Test
    fun `a name that is also a catalogue word is shown as it is`() {
        val card = cards(proposal("assetId" to SRV01, "criticality" to "low"), entities = listOf(AssistantEntity("asset", SRV01, "server")))
            .single()

        assertThat(card.summary).isEqualTo("Alterar o ativo «server».")
    }

    @Test
    fun `a newer change of the same record replaces the pending card, another record's does not`() {
        val older = cards(proposal("assetId" to SRV01, "criticality" to "low")).single()
        val same = cards(proposal("assetId" to SRV01, "criticality" to "high")).single()
        val other = cards(proposal("assetId" to SRV02, "criticality" to "low")).single()
        fun message() = conversationMessage(listOf(older))

        val replaced = message().apply { supersede(listOf(same)) }
        val kept = message().apply { supersede(listOf(other)) }

        assertThat(replaced.actions.single().state).isEqualTo(ProposedActionState.SUPERSEDED)
        assertThat(kept.actions.single().state).isEqualTo(ProposedActionState.PENDING)
        assertThat(StoredActions.read(replaced.actionsJson).single().request!!.method).isEqualTo("PATCH")
    }

    @Test
    fun `a confirmed edit links to the page that shows the record`() {
        val card = cards(proposal("assetId" to SRV01, "criticality" to "low")).single()

        assertThat(ProposedActionView.of(card).resultRoute).isEqualTo("assets")
        assertThat(ProposedActionView.of(card.copy(actionId = "update-service")).resultRoute).isEqualTo("assets")
    }

    @Test
    fun `a reference is a text param the AI fills in, of a write`() {
        val reference = UPDATE_ASSET.params.first()
        fun invalid(spec: AssistantActionSpec) = assertThat(actions(spec).all().map { it.id }).doesNotContain(spec.id)

        invalid(UPDATE_ASSET.copy(id = "personal", params = listOf(reference.copy(personal = true))))
        invalid(UPDATE_ASSET.copy(id = "number", request = AssistantRequestSpec("PATCH", "/x"), params = listOf(reference.copy(type = AssistantParamType.INTEGER))))
        invalid(UPDATE_ASSET.copy(id = "blank", params = listOf(reference.copy(entity = " "))))
    }
}
