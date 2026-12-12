package pt.alinha.core.aigateway.internal.conversation

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantContextProvider
import pt.alinha.core.aigateway.AssistantContextSection
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.HandoffReason
import pt.alinha.core.tenant.AssignedTenantReads
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.UUID

/** The consultant's inbox (ADR 0010, ADR 0018): each organization of the token read as itself, oldest first, no text. */
class HandoffInboxTest {
    private val acme = TenantId(UUID.randomUUID())
    private val beta = TenantId(UUID.randomUUID())
    private var current = acme
    private val tenants = object : TenantContext {
        override fun current() = current
        override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
        override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
    }
    private val permissions = object : Permissions { override fun has(resource: String, action: String) = true }

    private val t0 = Instant.parse("2026-12-10T10:00:00Z")
    private fun waiting(reason: HandoffReason, at: Instant) =
        Conversation(UUID.randomUUID(), "owner", ConversationKind.QUESTION, t0).apply { handOff(reason, at) }

    private val byTenant = mapOf(
        acme to listOf(waiting(HandoffReason.REQUESTED, t0.plusSeconds(60))),
        beta to listOf(waiting(HandoffReason.LOW_CONFIDENCE, t0), waiting(HandoffReason.OUT_OF_SCOPE, t0.plusSeconds(120))),
    )

    /** The repository answers with the current tenant's rows, as the tenant filter does. */
    private val repository = Proxy.newProxyInstance(
        javaClass.classLoader, arrayOf(ConversationRepository::class.java),
    ) { _, method, _ ->
        check(method.name == "findByStatusAndHandoffActiveTrueOrderByHandoffAtAscIdAsc") { "unexpected ${method.name}" }
        byTenant[current].orEmpty()
    } as ConversationRepository

    private val reads = object : AssignedTenantReads {
        override fun <T> readEach(block: () -> T): Map<TenantId, T> =
            listOf(acme, beta).associateWith { tenant -> current = tenant; block() }

        override fun <T> readOne(tenant: TenantId, block: () -> T): T = error("not used")
    }

    private fun organization(names: Map<TenantId, String?>) = object : AssistantContextProvider {
        override val id = "organization"
        override val label = "Organização"
        override fun contextFor(caller: AssistantCaller) =
            names[caller.tenant]?.let { AssistantContextSection(listOf(AssistantFact("Setor", "Indústria"), AssistantFact("Nome", it))) }
    }

    private fun inbox(vararg providers: AssistantContextProvider) =
        HandoffInbox(reads, repository, OrganizationNames(providers.toList(), tenants, permissions))

    @Test
    fun `lists the waiting conversations of every organization, oldest first, with the organization's name`() {
        val items = inbox(organization(mapOf(acme to "Acme, Lda.", beta to "Beta, S.A."))).waiting()

        assertThat(items.map { it.organizationName to it.reason })
            .containsExactly("Beta, S.A." to "low_confidence", "Acme, Lda." to "requested", "Beta, S.A." to "out_of_scope")
        assertThat(items.map { it.organizationId }).containsExactly(beta.value, acme.value, beta.value)
        assertThat(items.map { it.handedOffAt }).isSorted()
    }

    @Test
    fun `an organization without a readable name is shown generically`() {
        val items = inbox(organization(mapOf(acme to null, beta to "Beta, S.A."))).waiting()

        assertThat(items.single { it.organizationId == acme.value }.organizationName).isEqualTo("Organização")
        assertThat(inbox().waiting().map { it.organizationName }.toSet()).containsExactly("Organização")
    }

    @Test
    fun `a provider that fails does not fail the inbox`() {
        val failing = object : AssistantContextProvider {
            override val id = "organization"
            override val label = "Organização"
            override fun contextFor(caller: AssistantCaller): AssistantContextSection = error("boom")
        }

        assertThat(inbox(failing).waiting()).hasSize(3)
    }

    @Test
    fun `nobody assigned means an empty inbox`() {
        val none = object : AssignedTenantReads {
            override fun <T> readEach(block: () -> T): Map<TenantId, T> = emptyMap()
            override fun <T> readOne(tenant: TenantId, block: () -> T): T = error("not used")
        }

        assertThat(HandoffInbox(none, repository, OrganizationNames(emptyList(), tenants, permissions)).waiting()).isEmpty()
    }
}
