package pt.alinha.core.aigateway.internal.briefing

import pt.alinha.core.aigateway.AssistantContextSection
import pt.alinha.core.aigateway.AssistantFact
import pt.alinha.core.aigateway.BriefingSection
import pt.alinha.core.aigateway.BriefingStatus
import pt.alinha.core.aigateway.ClientBriefing

/**
 * The briefing as the assistant's facts (ADR 0024): one fact per section for the context, the section's items for the
 * `get_client_briefing` tool. Plain text for the model, which treats it as untrusted data; the core redacts it as it does
 * every fact (RNF13).
 */
internal object BriefingFacts {
    private const val MAX_VALUE = BriefingService.MAX_VALUE_CHARS
    const val NEXT_ACTIONS_LABEL = "Próximos passos"

    private val STATUS_TEXT = mapOf(
        BriefingStatus.OK to "em ordem",
        BriefingStatus.ATTENTION to "requer atenção",
        BriefingStatus.NONE to "sem dados",
    )

    /** One fact per section («Riscos e ativos»: «requer atenção. Ativos: 12; …»), then the next steps. */
    fun summary(briefing: ClientBriefing): List<AssistantFact> {
        val sections = briefing.sections.map { AssistantFact(it.title, summaryOf(it)) }
        val actions = briefing.nextActions.mapIndexed { i, a -> "${i + 1}) ${a.label} (${a.reason})" }
        val next = if (actions.isEmpty()) emptyList() else listOf(AssistantFact(NEXT_ACTIONS_LABEL, joined(actions)))
        return (sections + next).take(AssistantContextSection.MAX_FACTS)
    }

    /** The section's state, then each item as a fact. */
    fun detail(section: BriefingSection): List<AssistantFact> =
        (listOf(AssistantFact(section.title, STATUS_TEXT.getValue(section.status))) + section.items.map { AssistantFact(it.label, it.value) })
            .take(AssistantContextSection.MAX_FACTS)

    private fun summaryOf(section: BriefingSection): String {
        val head = STATUS_TEXT.getValue(section.status)
        val items = section.items.map { "${it.label}: ${it.value}" }
        return if (items.isEmpty()) head else "$head. ${joined(items, MAX_VALUE - head.length - 2)}"
    }

    /** [parts] joined with «; », whole parts only, at most [limit] characters. */
    private fun joined(parts: List<String>, limit: Int = MAX_VALUE): String {
        val out = StringBuilder()
        for (part in parts) {
            val next = if (out.isEmpty()) part else "; $part"
            if (out.length + next.length > limit) {
                if (out.isEmpty()) out.append(part.take(limit))
                break
            }
            out.append(next)
        }
        return out.toString()
    }
}
