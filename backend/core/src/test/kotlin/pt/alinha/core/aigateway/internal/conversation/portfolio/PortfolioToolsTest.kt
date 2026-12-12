package pt.alinha.core.aigateway.internal.conversation.portfolio

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantContextProvider
import pt.alinha.core.aigateway.AssistantContextSection
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.internal.OrganizationContextCollector
import pt.alinha.core.aigateway.internal.conversation.Conversation
import pt.alinha.core.aigateway.internal.conversation.ConversationKind
import pt.alinha.core.aigateway.internal.conversation.ConversationRepository
import pt.alinha.core.aigateway.internal.conversation.ConversationStatus
import pt.alinha.core.aigateway.internal.conversation.OrganizationNames
import pt.alinha.core.tenant.AssignedTenantReads
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import java.lang.reflect.Proxy
import java.time.Instant
import java.util.UUID

/** The portfolio assistant's tools (ADR 0028): the organization comes from the token, one client at a time. */
class PortfolioToolsTest {
    private val acme = TenantId(UUID.randomUUID())
    private val beta = TenantId(UUID.randomUUID())
    private val stranger = TenantId(UUID.randomUUID())
    private var current: TenantId? = null
    private var assigned = setOf(acme, beta)
    private var allowed = true
    private val readOneCalls = mutableListOf<TenantId>()

    private val tenants = object : TenantContext {
        override fun current() = current ?: error("No tenant")
        override fun assignedTenants() = assigned
        override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
        override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
    }
    private val permissions = object : Permissions { override fun has(resource: String, action: String) = allowed }

    private val reads = object : AssignedTenantReads {
        override fun <T> readEach(block: () -> T): Map<TenantId, T> =
            assigned.associateWith { tenant -> current = tenant; block().also { current = null } }

        override fun <T> readOne(tenant: TenantId, block: () -> T): T {
            require(tenant in assigned)
            readOneCalls += tenant
            current = tenant
            return try { block() } finally { current = null }
        }
    }

    private val now = Instant.parse("2026-12-12T10:00:00Z")
    private val repository = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ConversationRepository::class.java)) { _, method, args ->
        check(method.name == "findByStatus") { "unexpected ${method.name}" }
        when (current) {
            acme -> if (args[0] == ConversationStatus.HANDED_OFF) {
                listOf(Conversation(UUID.randomUUID(), "o", ConversationKind.QUESTION, now).apply { handOff(pt.alinha.core.aigateway.HandoffReason.REQUESTED, now) })
            } else emptyList()
            else -> emptyList<Conversation>()
        }
    } as ConversationRepository

    private val providers = listOf(
        object : AssistantContextProvider {
            override val id = "organization"
            override val label = "Organização"
            override fun contextFor(caller: AssistantCaller) = AssistantContextSection(
                listOf(AssistantFact("Nome", if (caller.tenant == acme) "Acme, Lda." else "Beta, S.A.")),
            )
        },
        object : AssistantContextProvider {
            override val id = "risks"
            override val label = "Riscos"
            override fun contextFor(caller: AssistantCaller) =
                AssistantContextSection(listOf(AssistantFact("Risco mais alto", if (caller.tenant == acme) "Fuga de dados" else "Ransomware")))
        },
    )

    private fun tools() = PortfolioTools(
        reads, tenants, permissions, repository, OrganizationNames(providers, tenants, permissions),
        OrganizationContextCollector(providers, tenants, permissions),
    )

    private fun overview(id: Any?) = tools().run(PortfolioTools.OVERVIEW, mapOf(PortfolioTools.ORGANIZATION_ID to id))

    @Test
    fun `an organization outside the token is invalid and is never read`() {
        val result = overview(stranger.value.toString())

        assertThat(result.status).isEqualTo(PortfolioTools.INVALID)
        assertThat(result.facts).isEmpty()
        assertThat(readOneCalls).isEmpty()
    }

    @Test
    fun `an id that is not a UUID or is missing is invalid, like one that does not exist`() {
        assertThat(overview("not-a-uuid").status).isEqualTo(PortfolioTools.INVALID)
        assertThat(overview(null).status).isEqualTo(PortfolioTools.INVALID)
        assertThat(overview(42).status).isEqualTo(PortfolioTools.INVALID)
        assertThat(overview(stranger.value.toString()).facts).isEqualTo(overview("not-a-uuid").facts)
    }

    @Test
    fun `nobody assigned reads nothing`() {
        assigned = emptySet()

        assertThat(overview(acme.value.toString()).status).isEqualTo(PortfolioTools.INVALID)
        assertThat(tools().run(PortfolioTools.SUMMARY, emptyMap()).status).isEqualTo(PortfolioTools.NOT_FOUND)
    }

    @Test
    fun `each client's facts stay in its own result`() {
        val first = overview(acme.value.toString())
        val second = overview(beta.value.toString())

        val firstText = first.facts.joinToString { it.label + it.value }
        val secondText = second.facts.joinToString { it.label + it.value }
        assertThat(firstText).contains("Fuga de dados").doesNotContain("Ransomware").doesNotContain("Beta")
        assertThat(secondText).contains("Ransomware").doesNotContain("Fuga de dados").doesNotContain("Acme")
        assertThat(first.subject).isEqualTo("Acme, Lda.")
        assertThat(first.facts.first().value).contains("não os misturar")
        assertThat(readOneCalls).containsExactly(acme, beta)
    }

    @Test
    fun `the summary has one labelled line per client, with the id to use`() {
        val result = tools().run(PortfolioTools.SUMMARY, emptyMap())

        assertThat(result.status).isEqualTo(PortfolioTools.OK)
        assertThat(result.facts.map { it.label }).containsExactlyInAnyOrder("Acme, Lda.", "Beta, S.A.")
        assertThat(result.facts.first { it.label == "Acme, Lda." }.value).contains(acme.value.toString()).contains("1 conversas")
        assertThat(result.facts.first { it.label == "Beta, S.A." }.value).contains(beta.value.toString()).contains("0 conversas")
    }

    @Test
    fun `without portfolio read nothing runs`() {
        allowed = false

        assertThat(tools().run(PortfolioTools.SUMMARY, emptyMap()).status).isEqualTo(PortfolioTools.DENIED)
        assertThat(overview(acme.value.toString()).status).isEqualTo(PortfolioTools.DENIED)
        assertThat(readOneCalls).isEmpty()
    }

    @Test
    fun `an unknown tool is invalid`() {
        assertThat(tools().run("delete_everything", emptyMap()).status).isEqualTo(PortfolioTools.INVALID)
    }

    @Test
    fun `the per client tool requires the organization id`() {
        val definition = tools().definition(PortfolioTools.OVERVIEW)!!.toMap()

        @Suppress("UNCHECKED_CAST")
        val parameters = definition["parameters"] as Map<String, Any?>
        assertThat(parameters["required"] as List<*>).containsExactly(PortfolioTools.ORGANIZATION_ID)
    }
}
