package pt.alinha.core.aigateway.internal.briefing

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantBriefingProvider
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.AssistantContextProvider
import pt.alinha.core.aigateway.AssistantContextSection
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.BriefingAction
import pt.alinha.core.aigateway.BriefingItem
import pt.alinha.core.aigateway.BriefingSection
import pt.alinha.core.aigateway.BriefingStatus
import pt.alinha.core.aigateway.internal.AssistantToolRegistry
import pt.alinha.core.aigateway.internal.OrganizationContextCollector
import pt.alinha.core.aigateway.internal.conversation.OrganizationNames
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import java.util.UUID

/** ADR 0024: the briefing grounds the assistant (a context section) and is a read tool, both for reviewers only. */
class ClientBriefingAssistantTest {
    private val tenant = TenantId(UUID.randomUUID())
    private var current = tenant
    private val tenants = object : TenantContext {
        override fun current() = current
        override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
        override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
    }
    private val granted = mutableSetOf("conversation:review")
    private val permissions = object : Permissions {
        override fun has(resource: String, action: String) = "$resource:$action" in granted
    }
    private val organization = object : AssistantContextProvider {
        override val id = "organization"
        override val label = "Organização"
        override fun contextFor(caller: AssistantCaller) = AssistantContextSection(listOf(AssistantFact("Nome", "Acme, Lda.")))
    }
    private val risks = object : AssistantBriefingProvider {
        override val id = "risk-assets"
        override val order = 30
        override fun briefingFor(caller: AssistantCaller) = BriefingSection(
            "risk-assets", "Riscos e ativos", BriefingStatus.ATTENTION,
            listOf(BriefingItem("Ativos", "12", "assets"), BriefingItem("Riscos altos", "3", "risks")),
            listOf(BriefingAction("Rever os riscos altos", "3 riscos altos", "risks", 30)),
        )
    }
    private val quiet = object : AssistantBriefingProvider {
        override val id = "code-repository"
        override fun briefingFor(caller: AssistantCaller) =
            BriefingSection("code-repository", "Repositório de código", BriefingStatus.NONE, listOf(BriefingItem("Ligação", "não ligado")))
    }
    private val service = BriefingService(listOf(risks, quiet), tenants, permissions, OrganizationNames(listOf(organization), tenants, permissions))
    private val contextProvider = BriefingContextProvider(provider(service))
    private val tool = GetClientBriefingTool(service, tenants)

    private fun provider(value: BriefingService) = object : ObjectProvider<BriefingService> {
        override fun getObject() = value
        override fun getObject(vararg args: Any?) = value
        override fun getIfAvailable() = value
        override fun getIfUnique() = value
    }

    private fun caller(for_: TenantId = tenant) = AssistantCaller(for_, permissions)

    @Test
    fun `the context has one section with a fact per area and the next steps`() {
        val facts = contextProvider.contextFor(caller())!!.facts

        assertThat(facts.map { it.label }).containsExactly("Riscos e ativos", "Repositório de código", "Próximos passos")
        assertThat(facts[0].value).isEqualTo("requer atenção. Ativos: 12; Riscos altos: 3")
        assertThat(facts[1].value).isEqualTo("sem dados. Ligação: não ligado")
        assertThat(facts[2].value).isEqualTo("1) Rever os riscos altos (3 riscos altos)")
    }

    @Test
    fun `the context joins the organization's sections as org briefing, cut and with the label`() {
        val collector = OrganizationContextCollector(listOf(organization, contextProvider), tenants, permissions)

        val sections = collector.collect()

        assertThat(sections.map { it["id"] }).containsExactly("org:briefing", "org:organization")
        assertThat(sections.first()["label"]).isEqualTo("Ficha do cliente")
    }

    @Test
    fun `the context and the tool give nothing to a caller who may not review`() {
        granted.clear()

        assertThat(contextProvider.contextFor(caller())).isNull()
        assertThat(tool.call(caller(), emptyMap())).isNull()
        assertThat(AssistantToolRegistry(listOf(tool)).offered(caller())).isEmpty()
    }

    @Test
    fun `the tool is offered to a reviewer and answers for the request's tenant only`() {
        assertThat(AssistantToolRegistry(listOf(tool)).offered(caller()).map { it.spec.name }).containsExactly("get_client_briefing")
        assertThat(tool.call(caller(for_ = TenantId(UUID.randomUUID())), emptyMap())).isNull()
    }

    @Test
    fun `the tool gives the summary, or one area's items`() {
        val summary = tool.call(caller(), emptyMap())!!.facts
        val detail = tool.call(caller(), mapOf("section" to "risk-assets"))!!.facts

        assertThat(summary.map { it.label }).containsExactly("Riscos e ativos", "Repositório de código", "Próximos passos")
        assertThat(detail.map { it.label to it.value })
            .containsExactly("Riscos e ativos" to "requer atenção", "Ativos" to "12", "Riscos altos" to "3")
        assertThat(tool.call(caller(), mapOf("section" to "nope"))).isNull()
    }

    @Test
    fun `the summary keeps every fact within the context's limits`() {
        val long = object : AssistantBriefingProvider {
            override val id = "organization"
            override fun briefingFor(caller: AssistantCaller) = BriefingSection(
                "organization", "Organização", BriefingStatus.OK, List(10) { BriefingItem("Item $it", "y".repeat(100)) },
            )
        }
        val big = BriefingService(listOf(long), tenants, permissions, OrganizationNames(listOf(organization), tenants, permissions))

        val facts = BriefingFacts.summary(big.current()!!)

        assertThat(facts.single().value.length).isLessThanOrEqualTo(BriefingService.MAX_VALUE_CHARS)
        assertThat(facts.single().value).endsWith("y".repeat(100))
    }
}
