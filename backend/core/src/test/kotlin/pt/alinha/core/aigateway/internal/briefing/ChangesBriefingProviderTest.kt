package pt.alinha.core.aigateway.internal.briefing

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageImpl
import org.springframework.data.domain.Pageable
import pt.alinha.core.access.Permissions
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.BriefingStatus
import pt.alinha.core.audit.AuditEntry
import pt.alinha.core.audit.AuditFilter
import pt.alinha.core.audit.AuditHistory
import pt.alinha.core.tenant.TenantContext
import pt.alinha.pluginapi.DomainEvent
import pt.alinha.pluginapi.TenantId
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** ADR 0024: what changed in the last 7 days, as counts per area: no payloads, no actors. */
class ChangesBriefingProviderTest {
    private val tenant = TenantId(UUID.randomUUID())
    private val tenants = object : TenantContext {
        override fun current() = tenant
        override fun <T> runAs(tenantId: TenantId, block: () -> T): T = error("not used")
        override fun <T> runAs(event: DomainEvent, block: () -> T): T = error("not used")
    }
    private val now = Instant.parse("2026-12-11T10:00:00Z")
    private val granted = mutableSetOf("audit:read-all")
    private val permissions = object : Permissions {
        override fun has(resource: String, action: String) = "$resource:$action" in granted
    }

    private fun entry(type: String) = AuditEntry(
        UUID.randomUUID(), "maria-the-actor", "x.updated", type, UUID.randomUUID().toString(),
        mapOf("name" to "secret payload"), null, now.minusSeconds(60),
    )

    private class FakeHistory(private val events: List<AuditEntry>) : AuditHistory {
        val filters = mutableListOf<AuditFilter>()
        override fun find(filter: AuditFilter, pageable: Pageable): Page<AuditEntry> {
            filters += filter
            val from = pageable.offset.toInt().coerceAtMost(events.size)
            val to = (from + pageable.pageSize).coerceAtMost(events.size)
            return PageImpl(events.subList(from, to), pageable, events.size.toLong())
        }
    }

    private fun provider(history: AuditHistory) = ChangesBriefingProvider(history, tenants, Clock.fixed(now, ZoneOffset.UTC))
    private fun caller(tenantId: TenantId = tenant) = AssistantCaller(tenantId, permissions)

    @Test
    fun `counts the last seven days' events per area, most changed first, without payloads or actors`() {
        val history = FakeHistory(List(5) { entry("risk") } + List(2) { entry("asset") } + entry("something-new") + entry("critical_service"))

        val section = provider(history).briefingFor(caller())!!

        assertThat(history.filters.single().from).isEqualTo(now.minusSeconds(7 * 86_400))
        assertThat(section.status).isEqualTo(BriefingStatus.OK)
        assertThat(section.items.map { it.label to it.value }).containsExactly(
            "Total nos últimos 7 dias" to "9 alterações",
            "Riscos" to "5 alterações",
            "Ativos" to "2 alterações",
            "Outras áreas" to "1 alteração",
            "Serviços críticos" to "1 alteração",
        )
        val text = section.items.joinToString { "${it.label} ${it.value}" }
        assertThat(text).doesNotContain("maria-the-actor", "secret payload", "x.updated", "something-new", "critical_service")
    }

    @Test
    fun `reads page after page and says when there are more than it counts`() {
        val history = FakeHistory(List(ChangesBriefingProvider.MAX_EVENTS + 150) { entry("risk") })

        val section = provider(history).briefingFor(caller())!!

        assertThat(history.filters).hasSize(ChangesBriefingProvider.MAX_EVENTS / ChangesBriefingProvider.PAGE_SIZE)
        assertThat(section.items.first().value).isEqualTo("mais de ${ChangesBriefingProvider.MAX_EVENTS} alterações")
        assertThat(section.items[1].value).isEqualTo("${ChangesBriefingProvider.MAX_EVENTS} alterações")
    }

    @Test
    fun `no events is a section with nothing to show`() {
        val section = provider(FakeHistory(emptyList())).briefingFor(caller())!!

        assertThat(section.status).isEqualTo(BriefingStatus.NONE)
        assertThat(section.items.single().value).isEqualTo("nenhuma nos últimos 7 dias")
    }

    @Test
    fun `is null without the permission to read the whole trail and for another tenant`() {
        assertThat(provider(FakeHistory(emptyList())).briefingFor(caller(TenantId(UUID.randomUUID())))).isNull()
        granted.clear()
        granted += "audit:read"
        assertThat(provider(FakeHistory(emptyList())).briefingFor(caller())).isNull()
    }
}
