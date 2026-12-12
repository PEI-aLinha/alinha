package pt.alinha.core.aigateway.internal.briefing

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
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
import pt.alinha.core.aigateway.internal.conversation.OrganizationNames
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** ADR 0024: the consultant's briefing is assembled from the plugins' sections, only for who may review. */
class BriefingServiceTest {
    private val tenant = TenantId(UUID.randomUUID())
    private val tenants = object : TenantContext {
        override fun current() = tenant
        override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
        override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
    }
    private val granted = mutableSetOf("conversation:review")
    private val permissions = object : Permissions {
        override fun has(resource: String, action: String) = "$resource:$action" in granted
    }
    private val now = Instant.parse("2026-12-11T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val organization = object : AssistantContextProvider {
        override val id = "organization"
        override val label = "Organização"
        override fun contextFor(caller: AssistantCaller) = AssistantContextSection(listOf(AssistantFact("Nome", "Acme, Lda.")))
    }

    private fun provider(
        id: String,
        order: Int = AssistantBriefingProvider.DEFAULT_ORDER,
        section: (AssistantCaller) -> BriefingSection? = { BriefingSection(id, id.uppercase(), BriefingStatus.OK, listOf(BriefingItem("a", "b"))) },
    ) = object : AssistantBriefingProvider {
        override val id = id
        override val order = order
        override fun briefingFor(caller: AssistantCaller) = section(caller)
    }

    private fun service(vararg providers: AssistantBriefingProvider) =
        BriefingService(providers.toList(), tenants, permissions, OrganizationNames(listOf(organization), tenants, permissions), clock)

    @Test
    fun `assembles the sections in order, with the organization's name and the time`() {
        val briefing = service(provider("risk-assets", 30), provider("organization", 10), provider("assessment", 20), provider("zeta", 30)).current()!!

        assertThat(briefing.organizationName).isEqualTo("Acme, Lda.")
        assertThat(briefing.generatedAt).isEqualTo(now)
        assertThat(briefing.sections.map { it.id }).containsExactly("organization", "assessment", "risk-assets", "zeta")
    }

    @Test
    fun `gives nothing to a caller without conversation review`() {
        granted.clear()
        granted += "assessment:read"

        assertThat(service(provider("organization")).current()).isNull()
    }

    @Test
    fun `a provider that declines or fails is skipped, the others still answer`() {
        val briefing = service(
            provider("organization") { null },
            provider("assessment") { error("database down") },
            provider("risk-assets"),
        ).current()!!

        assertThat(briefing.sections.map { it.id }).containsExactly("risk-assets")
    }

    @Test
    fun `each provider is asked for the current tenant and with the caller's permissions`() {
        var seen: AssistantCaller? = null
        service(provider("organization") { seen = it; null }).current()

        assertThat(seen!!.tenant).isEqualTo(tenant)
        assertThat(seen.can("conversation", "review")).isTrue()
        assertThat(seen.can("risk", "read")).isFalse()
    }

    @Test
    fun `the section carries its provider's id and an invalid id is left out`() {
        val briefing = service(
            provider("risk-assets") { BriefingSection("other", "Riscos", BriefingStatus.OK, emptyList()) },
            provider("Bad Id"),
        ).current()!!

        assertThat(briefing.sections.map { it.id }).containsExactly("risk-assets")
    }

    @Test
    fun `items are cut in number and length and a route that is not relative to the client area is dropped`() {
        val items = List(30) { BriefingItem("item $it", "x".repeat(900), if (it == 0) "risks" else "https://evil.example/x") } +
            BriefingItem(" ", "blank label") + BriefingItem("traversal", "v", "../secret")
        val section = service(provider("risk-assets") { BriefingSection("risk-assets", "Riscos", BriefingStatus.ATTENTION, items) })
            .current()!!.sections.single()

        assertThat(section.items).hasSize(BriefingService.MAX_ITEMS)
        assertThat(section.items.map { it.value.length }.toSet()).containsExactly(BriefingService.MAX_VALUE_CHARS)
        assertThat(section.items.first().route).isEqualTo("risks")
        assertThat(section.items.drop(1).map { it.route }).containsOnlyNulls()
    }

    @Test
    fun `routes are paths of the client area`() {
        assertThat(BriefingService.routeOf("assessment/roadmap")).isEqualTo("assessment/roadmap")
        assertThat(BriefingService.routeOf("integrations/code-repository")).isEqualTo("integrations/code-repository")
        assertThat(BriefingService.routeOf("/risks")).isNull()
        assertThat(BriefingService.routeOf("https://x.pt")).isNull()
        assertThat(BriefingService.routeOf("risks?x=1")).isNull()
        assertThat(BriefingService.routeOf("a/../b")).isNull()
        assertThat(BriefingService.routeOf(null)).isNull()
    }

    @Test
    fun `next actions are ordered by priority, then by section, and each has a reason`() {
        fun withActions(id: String, vararg actions: BriefingAction) =
            provider(id) { BriefingSection(id, id, BriefingStatus.ATTENTION, emptyList(), actions.toList()) }

        val briefing = service(
            withActions("assessment", BriefingAction("Validar o roteiro", "Resultados avaliados", "assessment/roadmap", priority = 10)),
            withActions("risk-assets", BriefingAction("Rever os riscos", "Há riscos altos", "risks", priority = 30), BriefingAction("Sem razão", " ", priority = 1)),
            withActions("code-repository", BriefingAction("Ligar o repositório", "Não está ligado", "integrations/code-repository", priority = 30)),
        ).current()!!

        assertThat(briefing.nextActions.map { it.label }).containsExactly("Validar o roteiro", "Ligar o repositório", "Rever os riscos")
            .doesNotContain("Sem razão")
        assertThat(briefing.nextActions.first().reason).isEqualTo("Resultados avaliados")
        assertThat(briefing.nextActions.first().route).isEqualTo("assessment/roadmap")
    }

    @Test
    fun `a briefing with no providers is empty, not an error`() {
        val briefing = service().current()!!

        assertThat(briefing.sections).isEmpty()
        assertThat(briefing.nextActions).isEmpty()
    }
}
