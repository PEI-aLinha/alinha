package pt.alinha.core.aigateway.internal.conversation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.BriefingStatus
import pt.alinha.core.aigateway.HandoffReason
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import java.lang.reflect.Proxy
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** ADR 0024: conversations waiting for the consultant, as counts and ages: never a message's text. */
class ConversationBriefingProviderTest {
    private val tenant = TenantId(UUID.randomUUID())
    private val tenants = object : TenantContext {
        override fun current() = tenant
        override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
        override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
    }
    private val now = Instant.parse("2026-12-11T10:00:00Z")
    private val granted = mutableSetOf("conversation:review")
    private val permissions = object : Permissions {
        override fun has(resource: String, action: String) = "$resource:$action" in granted
    }

    private fun handedOff(reason: HandoffReason, at: Instant) =
        Conversation(UUID.randomUUID(), "secret-owner-sub", ConversationKind.QUESTION, at, topic = "Tópico confidencial").apply { handOff(reason, at) }

    private fun held(at: Instant) =
        Conversation(UUID.randomUUID(), "secret-owner-sub", ConversationKind.POLICY_DRAFT, at, status = ConversationStatus.AWAITING_REVIEW)

    private fun provider(awaiting: List<Conversation> = emptyList(), handoffs: List<Conversation> = emptyList()): ConversationBriefingProvider {
        val repository = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ConversationRepository::class.java)) { _, method, args ->
            when (method.name) {
                "findByStatus" -> if (args[0] == ConversationStatus.AWAITING_REVIEW) awaiting else emptyList<Conversation>()
                "findByStatusAndHandoffActiveTrueOrderByHandoffAtAscIdAsc" -> handoffs
                else -> error("unexpected ${method.name}")
            }
        } as ConversationRepository
        return ConversationBriefingProvider(repository, tenants, Clock.fixed(now, ZoneOffset.UTC))
    }

    private fun caller(tenantId: TenantId = tenant) = AssistantCaller(tenantId, permissions)

    @Test
    fun `counts the conversations waiting, the oldest one's age in days and the reasons`() {
        val section = provider(
            awaiting = listOf(held(now.minusSeconds(3 * 86_400 + 60))),
            handoffs = listOf(handedOff(HandoffReason.REQUESTED, now.minusSeconds(86_400)), handedOff(HandoffReason.REQUESTED, now.minusSeconds(3_600))),
        ).briefingFor(caller())!!

        assertThat(section.status).isEqualTo(BriefingStatus.ATTENTION)
        assertThat(section.items.associate { it.label to it.value }).containsEntry("À espera de um consultor", "3 conversas")
            .containsEntry("A mais antiga espera há", "3 dias")
            .containsEntry("Motivos", "pedido pelo cliente: 2; resposta a rever: 1")
        assertThat(section.nextActions.single().label).isEqualTo("Rever as conversas à espera")
        assertThat(section.nextActions.single().reason).contains("3 conversas").contains("3 dia")
    }

    @Test
    fun `an empty inbox is in order and proposes nothing`() {
        val section = provider().briefingFor(caller())!!

        assertThat(section.status).isEqualTo(BriefingStatus.OK)
        assertThat(section.items.single().value).isEqualTo("nenhuma conversa")
        assertThat(section.nextActions).isEmpty()
    }

    @Test
    fun `never carries a topic, a text or who the conversation belongs to`() {
        val section = provider(handoffs = listOf(handedOff(HandoffReason.SENSITIVE_TOPIC, now.minusSeconds(60)))).briefingFor(caller())!!

        val text = section.items.joinToString { "${it.label} ${it.value}" } + section.nextActions.joinToString { "${it.label} ${it.reason}" }
        assertThat(text).doesNotContain("Tópico confidencial", "secret-owner-sub").contains("tema sensível")
    }

    @Test
    fun `is null without conversation review and for another tenant`() {
        assertThat(provider().briefingFor(caller(TenantId(UUID.randomUUID())))).isNull()
        granted.clear()
        assertThat(provider().briefingFor(caller())).isNull()
    }
}
