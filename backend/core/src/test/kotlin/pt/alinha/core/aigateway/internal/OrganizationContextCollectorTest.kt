package pt.alinha.core.aigateway.internal

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationEventPublisher
import org.springframework.transaction.support.TransactionOperations
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AiQuestionRequest
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantContextProvider
import pt.alinha.core.aigateway.AssistantContextSection
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.compliance.CatalogueRegistry
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import java.util.UUID

/** ADR 0017: what the plugins know about the organization, for the chat's question. */
class OrganizationContextCollectorTest {
    private val tenant = TenantId(UUID.randomUUID())
    private val tenants = object : TenantContext {
        override fun current(): TenantId = tenant
        override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
        override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
    }
    private val granted = mutableSetOf("risk:read")
    private val permissions = object : Permissions {
        override fun has(resource: String, action: String) = "$resource:$action" in granted
    }

    private fun provider(
        id: String,
        label: String = id,
        facts: (AssistantCaller) -> AssistantContextSection? = { AssistantContextSection(listOf(AssistantFact("a", "b"))) },
    ) = object : AssistantContextProvider {
        override val id = id
        override val label = label
        override fun contextFor(caller: AssistantCaller) = facts(caller)
    }

    private fun collect(vararg providers: AssistantContextProvider) =
        OrganizationContextCollector(providers.toList(), tenants, permissions).collect()

    @Test
    fun `collects every provider's section for the current tenant, as org ids`() {
        var seen: TenantId? = null
        val sections = collect(
            provider("risks", "Riscos") { seen = it.tenant; AssistantContextSection(listOf(AssistantFact("Total", "4"))) },
            provider("assets", "Ativos"),
        )

        assertThat(sections.map { it["id"] }).containsExactly("org:assets", "org:risks")
        assertThat(sections.last()).isEqualTo(
            mapOf("id" to "org:risks", "label" to "Riscos", "facts" to listOf(mapOf("label" to "Total", "value" to "4"))),
        )
        assertThat(seen).isEqualTo(tenant)
    }

    @Test
    fun `a failing provider is skipped and the others still answer`() {
        val sections = collect(provider("boom") { error("database down") }, provider("risks"))

        assertThat(sections.map { it["id"] }).containsExactly("org:risks")
    }

    @Test
    fun `a provider that declines for lack of permission is skipped`() {
        val sections = collect(
            provider("risks") { if (it.can("risk", "read")) AssistantContextSection(listOf(AssistantFact("a", "b"))) else null },
            provider("assessment") { if (it.can("assessment", "read")) AssistantContextSection(listOf(AssistantFact("a", "b"))) else null },
        )

        assertThat(sections.map { it["id"] }).containsExactly("org:risks")
    }

    @Test
    fun `facts are capped in number and length, and the whole context in size`() {
        val many = AssistantContextSection(List(100) { AssistantFact("f$it", "x".repeat(5000)) })
        val sections = collect(*Array(20) { provider("p$it") { many } })

        val facts = sections.first()["facts"] as List<*>
        assertThat(facts).hasSize(AssistantContextSection.MAX_FACTS)
        assertThat((facts.first() as Map<*, *>)["value"] as String).hasSize(OrganizationContextCollector.MAX_VALUE_CHARS)
        val size = tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsBytes(sections).size
        assertThat(size).isLessThanOrEqualTo(OrganizationContextCollector.MAX_TOTAL_BYTES + 2 * sections.size)
        assertThat(sections.size).isLessThan(20)
    }

    @Test
    fun `an invalid id and an empty section are skipped`() {
        assertThat(collect(provider("Bad Id"), provider("empty") { AssistantContextSection(emptyList()) })).isEmpty()
    }

    @Test
    fun `the sections go under untrusted, only when asked`() {
        val collector = OrganizationContextCollector(listOf(provider("risks")), tenants, permissions)
        val builder = QuestionContextBuilder(
            CatalogueRegistry("../../frameworks", ApplicationEventPublisher {}, TransactionOperations.withoutTransaction())
                .apply { onStartup() },
            collector,
        )

        val asked = builder.build(AiQuestionRequest("Que riscos tenho?", includeOrganizationContext = true))
        val page = builder.build(AiQuestionRequest("Que riscos tenho?"))

        assertThat(asked.keys).containsExactly("untrusted", "page")
        assertThat((asked["untrusted"] as Map<*, *>)["organization"] as List<*>).hasSize(1)
        assertThat((page["untrusted"] as Map<*, *>).keys).containsExactly("question")
    }
}
