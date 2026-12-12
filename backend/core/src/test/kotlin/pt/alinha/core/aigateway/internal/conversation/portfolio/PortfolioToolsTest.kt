package pt.alinha.core.aigateway.internal.conversation.portfolio

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantContextProvider
import pt.alinha.core.aigateway.AssistantContextSection
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.AssistantParamSpec
import pt.alinha.core.aigateway.AssistantParamType
import pt.alinha.core.aigateway.AssistantPermissionSpec
import pt.alinha.core.aigateway.AssistantTool
import pt.alinha.core.aigateway.AssistantToolResult
import pt.alinha.core.aigateway.AssistantToolSpec
import pt.alinha.core.aigateway.internal.AssistantToolRegistry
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

    private val seen = mutableListOf<Triple<TenantId, String?, Map<String, Any?>>>()
    private var denyTool = false

    private val assetsTool = object : AssistantTool {
        override val spec = AssistantToolSpec(
            "list_assets", "Ativos", "Lists the assets.", AssistantPermissionSpec("asset", "read"),
            listOf(AssistantParamSpec("limit", AssistantParamType.INTEGER, minimum = 1, maximum = 10)),
            progress = "A ver os ativos…",
        )
        override fun call(caller: AssistantCaller, args: Map<String, Any?>): AssistantToolResult? {
            seen += Triple(caller.tenant, caller.subject, args)
            return AssistantToolResult(listOf(AssistantFact("Ativos", if (caller.tenant == acme) "12 ativos Acme" else "3 ativos Beta")))
        }
    }
    private val ownTool = object : AssistantTool {
        override val spec = AssistantToolSpec("list_my_tasks", "As minhas tarefas", "Mine.", AssistantPermissionSpec("task", "read"))
        override fun call(caller: AssistantCaller, args: Map<String, Any?>) = AssistantToolResult(listOf(AssistantFact("x", "y")))
    }

    private fun tools(): PortfolioTools {
        val current = object : Permissions { override fun has(resource: String, action: String) = allowed && !(denyTool && resource == "asset") }
        return PortfolioTools(
            reads, tenants, current,
            repository, OrganizationNames(providers, tenants, permissions),
            OrganizationContextCollector(providers, tenants, permissions),
            AssistantToolRegistry(listOf(assetsTool, ownTool)),
            pt.alinha.core.aigateway.internal.AssistantActions(emptyList(), current),
        )
    }

    private fun clientAssets(id: Any?, vararg extra: Pair<String, Any?>) =
        tools().run("client_list_assets", mapOf(PortfolioTools.ORGANIZATION_ID to id) + extra)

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

    @Test
    fun `every read-only tool is offered per client with the organization id first, except those about the person`() {
        val names = tools().definitions.map { it.name }

        assertThat(names).contains("client_list_assets").doesNotContain("client_list_my_tasks")
        val definition = tools().definition("client_list_assets")!!
        assertThat(definition.params.map { it.name }).containsExactly(PortfolioTools.ORGANIZATION_ID, "limit")
        assertThat(definition.description).contains("ONE client")
        assertThat(definition.progress).isEqualTo("A ver os ativos…")
    }

    @Test
    fun `a per client tool runs as the named client, without its id and without a subject`() {
        val result = clientAssets(beta.value.toString(), "limit" to 5)

        assertThat(result.status).isEqualTo(PortfolioTools.OK)
        assertThat(result.subject).isEqualTo("Beta, S.A.")
        assertThat(result.facts.map { it.value }.joinToString()).contains("3 ativos Beta").doesNotContain("Acme").contains("não os misturar")
        assertThat(seen).containsExactly(Triple(beta, null, mapOf<String, Any?>("limit" to 5)))
    }

    @Test
    fun `a per client tool refuses an organization outside the token with the generic invalid`() {
        assertThat(clientAssets(stranger.value.toString()).status).isEqualTo(PortfolioTools.INVALID)
        assertThat(clientAssets("nope").status).isEqualTo(PortfolioTools.INVALID)
        assertThat(clientAssets(null).status).isEqualTo(PortfolioTools.INVALID)
        assertThat(seen).isEmpty()
        assertThat(readOneCalls).isEmpty()
    }

    @Test
    fun `a per client tool the consultant may not use is denied, and reads nothing`() {
        denyTool = true

        assertThat(clientAssets(acme.value.toString()).status).isEqualTo(PortfolioTools.DENIED)
        assertThat(seen).isEmpty()
    }

    @Test
    fun `the label of a cited per client section is the tool's`() {
        val tools = tools()

        assertThat(tools.labelOf("org:client-list-assets")).isEqualTo("Ativos")
        assertThat(tools.labelOf("org:client-list-assets-2")).isEqualTo("Ativos")
        assertThat(tools.labelOf("org:client-overview-3")).isEqualTo("Dados de um cliente")
        assertThat(tools.labelOf("org:other")).isNull()
    }
}
