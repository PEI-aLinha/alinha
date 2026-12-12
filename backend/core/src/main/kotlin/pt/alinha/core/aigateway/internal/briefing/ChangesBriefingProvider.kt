package pt.alinha.core.aigateway.internal.briefing

import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Component
import pt.alinha.core.aigateway.AssistantBriefingProvider
import pt.alinha.core.aigateway.AssistantCaller
import pt.alinha.core.aigateway.BriefingItem
import pt.alinha.core.aigateway.BriefingSection
import pt.alinha.core.aigateway.BriefingStatus
import pt.alinha.core.audit.AuditFilter
import pt.alinha.core.audit.AuditHistory
import pt.alinha.core.tenant.TenantContext
import java.time.Clock
import java.time.Duration

/**
 * What changed in the organization in the last [DAYS] days (ADR 0024), from the audit trail: how many events per area
 * (the record's type), nothing else. Never an event's details or payload and never who did it. Only for who reads the
 * whole trail (`audit:read-all`, the consultant); counts at most [MAX_EVENTS] events, and says so when there are more.
 */
@Component
class ChangesBriefingProvider(
    private val history: AuditHistory,
    private val tenants: TenantContext,
    private val clock: Clock = Clock.systemUTC(),
) : AssistantBriefingProvider {
    override val id = ID
    override val order = ORDER

    override fun briefingFor(caller: AssistantCaller): BriefingSection? {
        if (!caller.can("audit", "read-all")) return null
        if (runCatching { tenants.current() }.getOrNull() != caller.tenant) return null
        val since = clock.instant().minus(Duration.ofDays(DAYS))
        val newestFirst = Sort.by(Sort.Order.desc("occurredAt"), Sort.Order.desc("id"))
        val counts = linkedMapOf<String, Int>()
        var read = 0
        var total = 0L
        var page = 0
        while (read < MAX_EVENTS) {
            val found = history.find(AuditFilter(from = since), PageRequest.of(page++, PAGE_SIZE, newestFirst))
            total = found.totalElements
            found.content.forEach { counts.merge(areaOf(it.entityType), 1, Int::plus) }
            read += found.content.size
            if (!found.hasNext()) break
        }
        if (counts.isEmpty()) {
            return BriefingSection(ID, TITLE, BriefingStatus.NONE, listOf(BriefingItem("Alterações", "nenhuma nos últimos $DAYS dias")))
        }
        val more = total > MAX_EVENTS
        val items = counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { BriefingItem(it.key, if (it.value == 1) "1 alteração" else "${it.value} alterações") }
        val head = BriefingItem("Total nos últimos $DAYS dias", if (more) "mais de $MAX_EVENTS alterações" else "$total alterações")
        return BriefingSection(ID, TITLE, BriefingStatus.OK, listOf(head) + items)
    }

    /** The label of an audit entity type; a type nobody labelled counts under "Outras áreas", never as its internal name. */
    private fun areaOf(entityType: String): String = AREAS[entityType.replace('_', '-')] ?: OTHER_AREAS

    companion object {
        const val ID = "changes"
        private const val OTHER_AREAS = "Outras áreas"
        const val ORDER = 70
        const val DAYS = 7L
        const val PAGE_SIZE = 200
        const val MAX_EVENTS = 1000
        private const val TITLE = "Alterações nos últimos 7 dias"
        private val AREAS = mapOf(
            "asset" to "Ativos",
            "critical-service" to "Serviços críticos",
            "risk" to "Riscos",
            "assessment" to "Avaliação",
            "roadmap" to "Roteiro",
            "organization" to "Organização",
            "applicability" to "Âmbito regulatório",
            "cncs-qualification" to "Classificação NIS2",
            "task" to "Tarefas",
            "member" to "Equipa",
            "invitation" to "Convites",
            "conversation" to "Conversas do assistente",
            "report" to "Relatórios",
            "notification" to "Notificações",
        )
    }
}
